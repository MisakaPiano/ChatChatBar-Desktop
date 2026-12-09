package com.example.chatbar.domain.lanSync

import com.example.chatbar.domain.syncStore.*
import java.util.Collections
import java.util.UUID
import kotlinx.serialization.Serializable

/** Per-unit native receipt, not a peer baseline or a global 'everything seen was applied' watermark. */
@Serializable data class LanSyncGroupAppliedUnit(val valueHash: String?, val frontiers: Set<SyncVersionRef>) {
    init { require((valueHash == null || valueHash.matches(Regex("[a-f0-9]{64}"))) && frontiers.isNotEmpty()) { "SYNC_GROUP_APPLIED_UNIT" } }
}
enum class LanSyncGroupNativeStage {
    UNCHANGED, READY_CONTENT, READY_DELETION, READY_OBSERVATION,
    LOCAL_PROPOSAL, LOCAL_REDUCTION_REVIEW, CONFLICT, AUTHOR_FORK,
    WAITING_DEPENDENCY, LOCAL_RESOURCE_BLOCKED, RECORD_REVIEW, DEPENDENCY_HELD, INVALID_MIXED_GRAPH
}
data class LanSyncGroupNativeUnit(val unit: String, val stage: LanSyncGroupNativeStage,
    val currentHash: String?, val applied: LanSyncGroupAppliedUnit?, val frontiers: Set<SyncUnitFrontier>,
    val incoming: Map<SyncVersionRef, LanSyncGroupAvailableUnit>, val available: LanSyncGroupAvailableUnit? = null,
    val records: LanSyncGroupRecordGate? = null, val code: String? = null,
    val dependencyStatuses: Map<SyncVersionRef, LanSyncGroupDependencyStatus> = emptyMap())
class LanSyncGroupNativePlan internal constructor(val before: LanSyncSnapshot, val plan: LanSyncPlan, val checkpoint: SyncVersionRef,
    val heads: Set<SyncVersionRef>, val expected: Map<String, String>, val sourceFiles: Map<String, String>,
    val units: Map<String, LanSyncGroupNativeUnit>, val appliedBefore: Map<String, LanSyncGroupAppliedUnit>,
    val advances: Map<String, LanSyncGroupAppliedUnit>, val components: Map<String, Set<String>>,
    internal val blockedResourceUnits: Set<String>) {
    fun componentHasBlockedResource(unit: String): Boolean = componentHasBlockedResource(unit, blockedResourceUnits)

    internal fun componentHasBlockedResource(unit: String, blocked: Set<String>): Boolean =
        components[unit].orEmpty().any(blocked::contains)

    fun resolutionBlockedByLocalResources(choices: Map<String, LanSyncGroupResolutionChoice>): Boolean =
        resolutionBlockedByLocalResources(choices, blockedResourceUnits)

    internal fun resolutionBlockedByLocalResources(choices: Map<String, LanSyncGroupResolutionChoice>, blocked: Set<String>): Boolean =
        choices.any { (unit, choice) -> choice is LanSyncGroupResolutionChoice.Keep && componentHasBlockedResource(unit, blocked) }
    internal val recoveryHeldUnits: Set<String> get() = units.values.filter { it.code == LanSyncGroupNativePlanner.RECOVERY_HELD }.mapTo(linkedSetOf()) { it.unit }
}

/** Frozen native planning only. Source proposals stay unsigned; OS admission/custody/WAL still own mutation. */
object LanSyncGroupNativePlanner {
    internal const val RECOVERY_HELD = "SYNC_GROUP_APPLIED_RECOVERY_HELD"
    internal const val LOCAL_PRESET_REVIEW = "SYNC_GROUP_RECOVERED_LOCAL_PRESET_REVIEW"

    internal fun wasHeldByRecovery(reconciled: SyncInboxReconciliation, unit: String, state: LanSyncGroupAppliedUnit,
        reference: SyncVersionRef): Boolean = reconciled.recoveryHeldVersions[reference]?.changes?.get(unit)?.let {
        it.valueHash == state.valueHash
    } == true

    fun prepare(current: LanSyncCapture, reconciled: SyncInboxReconciliation,
        applied: Map<String, LanSyncGroupAppliedUnit>, dependencies: Map<LanSyncGroupMembershipRequest, LanSyncGroupDependencyResult>,
        recordEvidence: LanSyncGroupRecordEvidence, freshLocalRevisions: Set<String> = emptySet(),
        transaction: String = UUID.randomUUID().toString(), unpublishedLocalUnits: Set<String> = emptySet(),
        heldLocalUnits: Set<String> = emptySet(), localPresetsRequiringReview: Set<String> = emptySet()): LanSyncGroupNativePlan {
        val source = current.snapshot.let { it.copy(records = Collections.unmodifiableList(it.records.toList()),
            resources = Collections.unmodifiableMap(it.resources.toMap()), coveredTypes = Collections.unmodifiableSet(it.coveredTypes.toSet()),
            excludedTypes = Collections.unmodifiableSet(it.excludedTypes.toSet())) }
        source.validate(); LanSyncLocalCapture.validate(source)
        require(!reconciled.trustBlocked && reconciled.history != null && reconciled.ledgerCheckpoint != null) { "SYNC_GROUP_NATIVE_TRUST_VIEW" }
        val history = reconciled.history.snapshot(); val checkpoint = reconciled.ledgerCheckpoint
        recordEvidence.requireView(history, checkpoint)
        val indexLimit = source.records.firstNotNullOfOrNull(LanSyncRecord::metadataIndexLimit) ?: LanSyncMetadataBudget().maximumIndexCost
        var indexCost = 0L
        fun chargeIndex(amount: Long) {
            indexCost = lanSyncAddLength(indexCost, amount)
            require(indexCost <= indexLimit) { "SYNC_METADATA_INDEX_BUDGET" }
        }
        val localUnits = source.units(); val hashes = lanSyncUnitHashes(localUnits); val versions = history.admittedVersions().associateBy { it.reference() }
        require(unpublishedLocalUnits.all { it.length in 1..600 }) { "SYNC_GROUP_LOCAL_REVISION_UNIT" }
        val allUnits = sortedSetOf<String>()
        (localUnits.keys.asSequence() + applied.keys.asSequence() + versions.values.asSequence().flatMap { it.changes.keys.asSequence() } +
            unpublishedLocalUnits.asSequence()).forEach { unit ->
            if (allUnits.add(unit)) chargeIndex(768 + 4L * unit.length)
        }
        require(freshLocalRevisions.all { it in allUnits }) { "SYNC_GROUP_LOCAL_REVISION_UNIT" }
        val recoveryHeld = linkedSetOf<String>()
        applied.forEach { (unit, state) ->
            require(unit.length in 1..600 && state.frontiers.all { reference ->
                val change = versions[reference]?.changes?.get(unit)
                if (change != null) change.valueHash == state.valueHash
                else wasHeldByRecovery(reconciled, unit, state, reference).also { if (it) recoveryHeld += unit }
            }) { "SYNC_GROUP_APPLIED_EVIDENCE_MISSING" }
        }
        val rows = linkedMapOf<String, LanSyncGroupNativeUnit>()
        val forks = history.authorForks()
        val missingFormats = LanSyncMissingFormat.units(source)
        val waitingMemory = LanSyncLocalCapture.waitingUnits(source)
        for (unit in allUnits) {
            val before = applied[unit]; val local = hashes[unit]; val frontier = history.frontier(unit)
            val references = frontier.map { it.version }.toSet()
            val dependencyStatuses = linkedMapOf<SyncVersionRef, LanSyncGroupDependencyStatus>()
            val incomingViews = frontier.mapNotNull { item ->
                val result = dependencies[LanSyncGroupMembershipRequest(item.version, unit)]
                val available = result?.available
                if (result?.stage != LanSyncGroupDependencyStage.UNIT_CONTENT_AVAILABLE || available == null) {
                    if (item.change.content != null && result != null) dependencyStatuses[item.version] = result.status()
                    null
                } else {
                    require(available.checkpoint == checkpoint && available.version == item.version && available.decoded.payload.unit == unit &&
                        available.decoded.plaintext == item.change.content && available.decoded.valueHash == item.change.valueHash &&
                        available.decoded.payload.coveredTypes == source.coveredTypes) { "SYNC_GROUP_NATIVE_DEPENDENCY_VIEW" }
                    item.version to available
                }
            }.toMap()
            fun row(stage: LanSyncGroupNativeStage, available: LanSyncGroupAvailableUnit? = null,
                records: LanSyncGroupRecordGate? = null, code: String? = null) =
                LanSyncGroupNativeUnit(unit, stage, local, before, Collections.unmodifiableSet(frontier), Collections.unmodifiableMap(incomingViews),
                    available, records, code, Collections.unmodifiableMap(dependencyStatuses))
            if (unit in recoveryHeld) {
                rows[unit] = row(LanSyncGroupNativeStage.DEPENDENCY_HELD, code = RECOVERY_HELD)
                continue
            }
            if (unit in current.blockedResourceUnits) {
                val code = when (unit) {
                    in missingFormats -> LanSyncMissingFormat.CODE
                    in waitingMemory -> LanSyncLocalCapture.MEMORY_WAITING
                    in current.missingImageUnits -> LanSyncMissingImage.CODE
                    else -> "SYNC_GROUP_LOCAL_RESOURCE_BLOCKED"
                }
                rows[unit] = row(LanSyncGroupNativeStage.LOCAL_RESOURCE_BLOCKED, code = code)
                continue
            }
            val ownCommittedValue = unit !in freshLocalRevisions && frontier.singleOrNull()?.let { fact ->
                versions.getValue(fact.version).author == source.deviceId && fact.change.valueHash == local
            } == true
            // First enrollment may already contain the exact signed shared value (for example projected presets).
            // It still traverses record-evidence/dependency/graph gates below; explicit restorations stay fresh.
            val initialEquivalent = before == null && local != null && unit !in freshLocalRevisions &&
                frontier.singleOrNull()?.change?.valueHash == local
            val dirty = !ownCommittedValue && !initialEquivalent && (unit in freshLocalRevisions || if (before == null) local != null else local != before.valueHash)
            if (dirty) {
                val gate = recordEvidence.checkProposal(unit, localUnits[unit].orEmpty().map { it.key }.toSet()) { former, removal ->
                    applied[former]?.frontiers?.any { history.isAncestorOrSelf(removal, it) } == true
                }
                rows[unit] = when {
                    source.deviceId in forks -> row(LanSyncGroupNativeStage.AUTHOR_FORK, code = "SYNC_GROUP_LOCAL_AUTHOR_FORK")
                    !gate.permitsContent -> row(LanSyncGroupNativeStage.RECORD_REVIEW, records = gate, code = "SYNC_GROUP_SOURCE_RECORD_REVIEW")
                    local == null && before?.valueHash != null -> row(LanSyncGroupNativeStage.LOCAL_REDUCTION_REVIEW, code = "SYNC_GROUP_UNSIGNED_LOCAL_DELETION")
                    frontier.isNotEmpty() && references != before?.frontiers -> row(LanSyncGroupNativeStage.CONFLICT, code = "SYNC_GROUP_LOCAL_AND_INCOMING_CHANGED")
                    else -> row(LanSyncGroupNativeStage.LOCAL_PROPOSAL, code =
                        if (before == null && unit in localPresetsRequiringReview) LOCAL_PRESET_REVIEW else "SYNC_GROUP_UNSIGNED_LOCAL_CHANGE")
                }
                continue
            }
            if (references == before?.frontiers || frontier.isEmpty()) { rows[unit] = row(LanSyncGroupNativeStage.UNCHANGED); continue }
            if (frontier.any { versions.getValue(it.version).author in forks }) { rows[unit] = row(LanSyncGroupNativeStage.AUTHOR_FORK); continue }
            if (frontier.size != 1) { rows[unit] = row(LanSyncGroupNativeStage.CONFLICT, code = "SYNC_GROUP_MULTIPLE_UNIT_FRONTIERS"); continue }
            val incoming = frontier.single()
            if (incoming.change.content == null) {
                rows[unit] = row(if (local == null) LanSyncGroupNativeStage.READY_OBSERVATION else LanSyncGroupNativeStage.READY_DELETION)
                continue
            }
            val gate = recordEvidence.checkCommitted(incoming.version, unit)
            if (!gate.permitsContent) { rows[unit] = row(LanSyncGroupNativeStage.RECORD_REVIEW, records = gate); continue }
            val result = dependencies[LanSyncGroupMembershipRequest(incoming.version, unit)]
            val available = incomingViews[incoming.version]
            if (available == null) {
                rows[unit] = row(LanSyncGroupNativeStage.WAITING_DEPENDENCY, code = result?.code); continue
            }
            rows[unit] = row(if (local == incoming.change.valueHash) LanSyncGroupNativeStage.READY_OBSERVATION else LanSyncGroupNativeStage.READY_CONTENT, available)
        }

        // A record move, strict live-format reference or immutable media identity is one native component.
        val links = allUnits.associateWith { linkedSetOf<String>() }
        fun link(owners: Set<String>) {
            val first = owners.firstOrNull() ?: return
            owners.forEach { unit ->
                if (unit != first && links.getValue(first).add(unit)) {
                    chargeIndex(144)
                    links.getValue(unit).add(first)
                }
            }
        }
        val records = sequence {
            for ((unit, group) in localUnits) for (record in group) yield(unit to record)
            for (row in rows.values) {
                for (candidate in row.incoming.values) {
                    for (record in candidate.decoded.payload.records) yield(row.unit to record)
                }
            }
        }
        val owners = linkedMapOf<String, MutableSet<String>>()
        records.forEach { (unit, record) ->
            chargeIndex(256 + 4L * (record.type.length + record.id.length))
            owners.getOrPut(record.key) { linkedSetOf() }.add(unit)
        }
        owners.values.forEach(::link)
        records.filter { it.second.type == "chat_sessions" }.forEach { (unit, session) ->
            session.text("formatCardId")?.let { format ->
                val key = "format_cards/$format"
                val stable = rows[key]?.stage == LanSyncGroupNativeStage.UNCHANGED && key !in unpublishedLocalUnits &&
                    key !in heldLocalUnits && localUnits[key].orEmpty().any { it.key == key }
                if (!stable) link(owners[key].orEmpty() + listOfNotNull(key.takeIf { it in allUnits }) + unit)
            }
        }
        val mediaOwners = linkedMapOf<String, MutableSet<String>>()
        records.forEach { (unit, record) -> LanSyncWorkspace.mapResources(record.body) { reference, _ ->
            val media = if (reference.startsWith("ccb-lan-v1/")) {
                val parts = reference.split('/'); require(parts.size == 5) { "SYNC_RESOURCE_REFERENCE" }
                "${parts[1]}/${parts[2]}"
            } else LanSyncMissingImage.mediaId(reference)?.let { "images/$it" }
            if (media != null && mediaOwners.getOrPut(media) { linkedSetOf() }.add(unit)) chargeIndex(240)
            reference
        } }
        mediaOwners.values.forEach { link(it) }
        val remaining = allUnits.toMutableSet(); val processed = linkedSetOf<String>()
        val components = linkedMapOf<String, Set<String>>()
        var target = source
        while (remaining.isNotEmpty()) {
            val first = remaining.first()
            val component = linkedSetOf(first)
            val queue = java.util.ArrayDeque<String>(); queue.add(first)
            while (queue.isNotEmpty()) {
                links.getValue(queue.removeFirst()).forEach { if (component.add(it)) queue.add(it) }
            }
            remaining.removeAll(component)
            val frozen = Collections.unmodifiableSet(component.toSet()); component.forEach { components[it] = frozen }
            if (component.any { it in recoveryHeld }) {
                component.forEach { unit -> rows[unit] = rows.getValue(unit).copy(stage = LanSyncGroupNativeStage.DEPENDENCY_HELD, code = RECOVERY_HELD) }
                continue
            }
            val ready = component.filter { rows.getValue(it).stage in readyStages }.toSet()
            if (ready.isEmpty()) continue
            if (component.any { rows.getValue(it).stage !in readyStages + LanSyncGroupNativeStage.UNCHANGED }) {
                ready.forEach { rows[it] = rows.getValue(it).copy(stage = LanSyncGroupNativeStage.DEPENDENCY_HELD, code = "SYNC_GROUP_NATIVE_COMPONENT_HELD") }
                continue
            }
            try {
                val candidate = replace(target, ready, rows)
                LanSyncLocalCapture.requireRetained(source, candidate)
                candidate.validate(); LanSyncLocalCapture.validate(candidate)
                val expectedHashes = target.hashes().toMutableMap()
                ready.forEach { unit -> rows.getValue(unit).frontiers.single().change.valueHash.let { if (it == null) expectedHashes.remove(unit) else expectedHashes[unit] = it } }
                require(candidate.hashes() == expectedHashes) { "SYNC_GROUP_NATIVE_COMPONENT_REGROUPED" }
                target = candidate; processed += ready
            } catch (failure: IllegalArgumentException) {
                val code = failure.message?.takeIf { it.matches(Regex("SYNC_[A-Z0-9_]{1,100}")) } ?: "SYNC_GROUP_NATIVE_MIXED_GRAPH"
                ready.forEach { rows[it] = rows.getValue(it).copy(stage = LanSyncGroupNativeStage.INVALID_MIXED_GRAPH, code = code) }
            }
        }
        val advances = processed.associateWith { unit ->
            val frontier = rows.getValue(unit).frontiers.single()
            LanSyncGroupAppliedUnit(frontier.change.valueHash, setOf(frontier.version))
        }
        return LanSyncGroupNativePlan(source, LanSyncPlan(transaction, target, emptyMap()), checkpoint, Collections.unmodifiableSet(history.heads()),
            Collections.unmodifiableMap(hashes), Collections.unmodifiableMap(current.sourceFiles.toMap()), Collections.unmodifiableMap(rows),
            Collections.unmodifiableMap(applied.mapValues { (_, value) -> value.copy(frontiers = Collections.unmodifiableSet(value.frontiers.toSet())) }),
            Collections.unmodifiableMap(advances), Collections.unmodifiableMap(components),
            Collections.unmodifiableSet(current.blockedResourceUnits.toSet()))
    }
    /** Rebuild both target and receipts from complete allowed components; never filter receipts alone. */
    internal fun restrict(native: LanSyncGroupNativePlan, blockedUnits: Set<String>): LanSyncGroupNativePlan {
        val blocked = blockedUnits.filter { it in native.units }.flatMap { native.components.getValue(it) }.toSet()
        if (blocked.isEmpty()) return native
        val advances = native.advances.filterKeys { it !in blocked }
        val rows = native.before.units().filterKeys { it !in advances }.values.flatten() +
            native.plan.snapshot.units().filterKeys { it in advances }.values.flatten()
        val references = LanSyncScope.referencedResources(rows)
        val snapshot = native.before.copy(records = Collections.unmodifiableList(rows), resources = Collections.unmodifiableMap(
            (native.before.resources + native.plan.snapshot.resources).filterKeys(references::contains)))
        snapshot.validate(); LanSyncLocalCapture.validate(snapshot)
        val units = native.units.mapValues { (unit, row) -> if (unit in blocked &&
            row.code != RECOVERY_HELD &&
            row.stage != LanSyncGroupNativeStage.UNCHANGED && row.stage != LanSyncGroupNativeStage.LOCAL_RESOURCE_BLOCKED)
            row.copy(stage = LanSyncGroupNativeStage.DEPENDENCY_HELD, code = "SYNC_GROUP_RESOLUTION_HELD") else row }
        return LanSyncGroupNativePlan(native.before, native.plan.copy(snapshot = snapshot), native.checkpoint, native.heads,
            native.expected, native.sourceFiles, Collections.unmodifiableMap(units), native.appliedBefore,
            Collections.unmodifiableMap(advances), native.components, native.blockedResourceUnits)
    }
    private val readyStages = setOf(LanSyncGroupNativeStage.READY_CONTENT, LanSyncGroupNativeStage.READY_DELETION, LanSyncGroupNativeStage.READY_OBSERVATION)
    private fun replace(current: LanSyncSnapshot, units: Set<String>, rows: Map<String, LanSyncGroupNativeUnit>): LanSyncSnapshot {
        val available = units.mapNotNull { rows.getValue(it).available }
        val records = current.units().filterKeys { it !in units }.values.flatten() + available.flatMap { it.decoded.payload.records }
        val references = LanSyncScope.referencedResources(records)
        val resources = current.resources.toMutableMap()
        available.forEach { item -> item.decoded.payload.resources.forEach { (hash, size) ->
            require(resources[hash]?.let { it == size } != false) { "SYNC_RESOURCE_MANIFEST" }; resources[hash] = size
        } }
        return current.copy(records = Collections.unmodifiableList(records), resources = Collections.unmodifiableMap(resources.filterKeys(references::contains)))
    }
}
