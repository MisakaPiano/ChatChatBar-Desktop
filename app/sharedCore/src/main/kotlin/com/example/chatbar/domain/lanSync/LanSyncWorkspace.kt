package com.example.chatbar.domain.lanSync

import kotlinx.serialization.Serializable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.encoding.decodeStructure
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.*
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.UUID

data class LanSyncCapture(val snapshot: LanSyncSnapshot, val blobs: Map<String, Path>,
    val sourceFiles: Map<String, String>, private val release: (() -> Unit)? = null,
    val blockedResourceUnits: Set<String> = emptySet(),
    val missingImageUnits: Set<String> = emptySet()) : java.io.Closeable {
    override fun close() { release?.invoke() }
}

/** Runs only inside the platform's exclusive data admission, after its writers have drained. */
class LanSyncWorkspace(val dataRoot: Path, private val stateRoot: Path,
    private val resolveResource: (String) -> Path,
    private val assetResource: (String) -> ByteArray? = { null },
    private val audioResource: (String, String, String, Path) -> String = { _, _, _, file -> file.toString() },
    private val observeJournal: (String, Int) -> Unit = { _, _ -> },
    private val validateResource: (String, Path, LanSyncRecord) -> Unit = { _, _, _ -> },
    private val resourceReference: (String, Path) -> String = { _, path -> path.toString() },
    private val recoveryVault: LanSyncRecoveryVault? = null,
    private val budget: LanSyncResourceBudget = LanSyncResourceBudget(),
    internal val metadataBudget: LanSyncMetadataBudget = LanSyncMetadataBudget(),
    private val imagePreviewRaster: ((Path, LanSyncRecord) -> ByteArray)? = null,
) {
    init { Files.createDirectories(stateRoot); lanSyncSafe(stateRoot, true) }
    private val imageRoot = dataRoot.resolve("images")
    internal val recordBodies by lazy { LanSyncRecordBodies(stateRoot.resolve("decoded-records"), metadataBudget) }
    val recovery: LanSyncRecoveryVault by lazy {
        recoveryVault ?: LanSyncRecoveryVault(stateRoot.resolve("recovery"), budget, objectStore = resourceStore,
            metadataBudget = metadataBudget)
    }
    val resourceStore: LanSyncResourceStore by lazy { LanSyncResourceStore(stateRoot.resolve("resources"), budget) }

    fun previewImage(record: LanSyncRecord, reference: String): LanSyncImagePreview {
        val image = requireNotNull(LanSyncReviewImages.references(record).firstOrNull { it.reference == reference }) { "SYNC_IMAGE_REFERENCE" }
        val file = resourceStore.cached(image.hash)
        val postProcess = LanSyncPostProcess.record(record) != null
        LanSyncPostProcess.validateImageHash(record, image.field, image.hash)
        validateResource("images", file, record)
        return LanSyncImagePreview(UUID.randomUUID().toString(), record, reference, image.hash, file, postProcess)
    }

    fun readImagePreview(preview: LanSyncImagePreview): ByteArray {
        val expected = requireNotNull(LanSyncReviewImages.references(preview.record).firstOrNull { it.reference == preview.reference }) { "SYNC_IMAGE_REFERENCE" }
        val path = resourceStore.cached(expected.hash)
        require(path == preview.path && expected.hash == preview.hash) { "SYNC_IMAGE_REFERENCE" }
        require(LanSyncResourceStore.hashFile(path, Files.size(path)) == expected.hash) { "SYNC_IMAGE_DAMAGED" }
        validateResource("images", path, preview.record)
        imagePreviewRaster?.let { return it(path, preview.record) }
        val maximum = if (LanSyncPostProcess.record(preview.record) == null) 32 * 1024 * 1024
            else com.example.chatbar.domain.image.NovelAiPostProcessResultRecord.MAX_IMAGE_BYTES
        val bytes = lanSyncRead(path, maximum)
        require(lanSyncHash(bytes) == expected.hash) { "SYNC_IMAGE_DAMAGED" }
        validateResource("images", path, preview.record)
        return bytes
    }

    fun protectBeforeApply(plan: LanSyncPlan, expected: Map<String, String>, deviceId: String,
        projection: LanSyncProjection = LanSyncProjection(), isolateLocalImages: Boolean = false): LanSyncRecoveryEntry? =
        capture(deviceId, projection, isolateLocalImages).use { current ->
        plan.snapshot.validate()
        if (isolateLocalImages) {
            LanSyncLocalCapture.requireRetained(current.snapshot, plan.snapshot)
            LanSyncLocalCapture.validate(plan.snapshot)
        } else LanSyncScope.validateGraph(plan.snapshot)
        require(current.snapshot.hashes() == expected) { "SYNC_LOCAL_CHANGED_REVIEW_AGAIN" }
        requireRetainedUnits(current, plan.snapshot, isolateLocalImages)
        recovery.protect(dataRoot, current, plan, projection)
    }

    fun protectPeerBeforeApply(plan: LanSyncPlan, peerBefore: LanSyncSnapshot, deviceId: String,
        projection: LanSyncProjection = LanSyncProjection()): LanSyncRecoveryEntry? {
        val overlay = LanSyncPartialReview.localPlan(plan, peerBefore.deviceId)
        val target = overlay.copy(snapshot = overlay.snapshot.copy(deviceId = peerBefore.deviceId))
        val blobs = peerBefore.resources.mapValues { (hash, size) ->
            requireNotNull(resourceStore.completed(hash, size)) { "SYNC_RECOVERY_RESOURCE_MISSING" }
        }
        return recovery.protectPeer(deviceId, LanSyncCapture(peerBefore, blobs, emptyMap()), target, projection)
    }

    fun prepareRecovery(transaction: String, unit: String, deviceId: String,
        projection: LanSyncProjection = LanSyncProjection(), isolateLocalImages: Boolean = false): LanSyncRestorePreview {
        recover()
        val entry = requireNotNull(recovery.read(transaction)) { "SYNC_RECOVERY_MISSING" }
        requireRecoveryProjection(entry, projection)
        return capture(deviceId, projection, isolateLocalImages).use { current ->
            LanSyncRecoveryRestore.prepare(entry, recovery.snapshot(entry), recovery.affected(entry), current.snapshot, unit)
                .also { requireRetainedUnits(current, it.plan.snapshot, isolateLocalImages) }
        }
    }

    private fun requireRecoveryProjection(entry: LanSyncRecoveryEntry, projection: LanSyncProjection) {
        val original = recovery.sourceProjection(entry)
        require(original == projection || original == null && projection.bindings.isEmpty()) { "SYNC_RECOVERY_PROJECTION" }
    }

    fun applyRecovery(preview: LanSyncRestorePreview, deviceId: String,
        projection: LanSyncProjection = LanSyncProjection(), isolateLocalImages: Boolean = false,
        trackReload: Boolean = false): LanSyncRestoreRevision {
        recover()
        require(preview.id.matches(Regex("[a-f0-9-]{36}"))) { "SYNC_RECOVERY_REVISION" }
        val entry = requireNotNull(recovery.read(preview.sourceTransaction)) { "SYNC_RECOVERY_MISSING" }
        require(entry.snapshotHash == preview.sourceSnapshotHash && (entry.custodyDevice ?: entry.sourceDevice) == deviceId) { "SYNC_RECOVERY_SOURCE_CHANGED" }
        requireRecoveryProjection(entry, projection)
        val path = stateRoot.resolve("restore-intent-${preview.id}.json")
        val previous = LanSyncJsonFiles.read(path, LanSyncRestoreRevision.serializer())
        previous?.let {
            require(it.revision == preview.id && it.sourceTransaction == preview.sourceTransaction &&
                it.sourceSnapshotHash == preview.sourceSnapshotHash && it.unit == preview.unit && it.sourceDevice == deviceId &&
                it.previewBinding == preview.binding && (it.restoredUnits.isEmpty() || it.restoredUnits == preview.restoredUnits)) { "SYNC_RECOVERY_REVISION" }
            if (applied(it.revision)) return finishRecoveryRevision(path, it)
        }
        capture(deviceId, projection, isolateLocalImages).use { current ->
            val fresh = LanSyncRecoveryRestore.prepare(entry, recovery.snapshot(entry), recovery.affected(entry),
                current.snapshot, preview.unit, preview.id)
            require(fresh.binding == preview.binding && fresh.hasChanges) { "SYNC_RECOVERY_SOURCE_CHANGED" }
            requireRetainedUnits(current, fresh.plan.snapshot, isolateLocalImages)
            val revision = previous ?: LanSyncRestoreRevision(preview.id, entry.transaction, entry.snapshotHash,
                preview.unit, deviceId, preview.binding, System.currentTimeMillis(), restoredUnits = preview.restoredUnits,
                reloadPending = trackReload)
            if (previous == null) LanSyncJsonFiles.write(path, LanSyncRestoreRevision.serializer(), revision)
            val localFields = recovery.restoredLocalFields(entry, fresh.restoredRecords.map { it.key }.toSet(), projection)
            apply(fresh.plan, fresh.expected, deviceId, current.blobs + recovery.blobs(entry), projection, localFields,
                isolateLocalImages = isolateLocalImages)
            return finishRecoveryRevision(path, revision)
        }
    }

    private fun finishRecoveryRevision(path: Path, revision: LanSyncRestoreRevision): LanSyncRestoreRevision {
        require(path.fileName.toString() == "restore-intent-${revision.revision}.json" &&
            revision.revision.matches(Regex("[a-f0-9-]{36}")) && applied(revision.revision)) { "SYNC_RECOVERY_REVISION" }
        val complete = revision.copy(applied = true)
        if (complete != revision) LanSyncJsonFiles.write(path, LanSyncRestoreRevision.serializer(), complete)
        return complete
    }

    /** Receipt-backed local revisions, never timestamps or content equality as causal evidence. */
    fun completedRecoveries(deviceId: String): List<LanSyncRestoreRevision> =
        Files.newDirectoryStream(stateRoot, "restore-intent-*.json").use { files -> files.mapNotNull { path ->
            metadataBudget.validate(path)
            val revision = requireNotNull(LanSyncJsonFiles.read(path, LanSyncRestoreRevision.serializer()))
            require(revision.revision.matches(Regex("[a-f0-9-]{36}")) && path.fileName.toString() == "restore-intent-${revision.revision}.json") { "SYNC_RECOVERY_REVISION" }
            if (revision.sourceDevice != deviceId || !revision.applied) return@mapNotNull null
            require(applied(revision.revision)) { "SYNC_RECOVERY_REVISION" }
            val entry = requireNotNull(recovery.read(revision.sourceTransaction)) { "SYNC_RECOVERY_MISSING" }
            require(entry.snapshotHash == revision.sourceSnapshotHash && (entry.custodyDevice ?: entry.sourceDevice) == deviceId &&
                revision.unit in recovery.affected(entry)) { "SYNC_RECOVERY_SOURCE_CHANGED" }
            revision.copy(restoredUnits = revision.restoredUnits.ifEmpty { setOf(revision.unit) }.toSet())
        } }

    internal fun acknowledgeRecoveryReload(revision: LanSyncRestoreRevision) {
        require(revision.applied && revision.reloadPending && verifiedApplied(revision.revision)) { "SYNC_RECOVERY_RELOAD_CHANGED" }
        val path = stateRoot.resolve("restore-intent-${revision.revision}.json")
        require(LanSyncJsonFiles.read(path, LanSyncRestoreRevision.serializer()) == revision) { "SYNC_RECOVERY_RELOAD_CHANGED" }
        LanSyncJsonFiles.write(path, LanSyncRestoreRevision.serializer(), revision.copy(reloadPending = false))
    }

    fun captureGroup(deviceId: String, projection: LanSyncProjection = LanSyncProjection()): LanSyncCapture =
        capture(deviceId, projection, isolateLocalImages = true)

    fun capture(deviceId: String, projection: LanSyncProjection = LanSyncProjection()): LanSyncCapture =
        capture(deviceId, projection, isolateLocalImages = false)

    private fun capture(deviceId: String, projection: LanSyncProjection, isolateLocalImages: Boolean): LanSyncCapture {
        lanSyncSafe(dataRoot, true)
        val scratch = LanSyncScratch(stateRoot, "capture"); val frozen = scratch.directory
        var returned = false
        try {
        val blobs = linkedMapOf<String, Path>(); val resources = linkedMapOf<String, Long>()
        val records = mutableListOf<LanSyncRecord>(); val sourceFiles = linkedMapOf<String, String>()
        val checkedResources = hashSetOf<Triple<String, String, String>>()
        val blockedRecords = hashSetOf<String>()
        val imageAvailability = hashMapOf<Path, OwnedImageAvailability>()
        val excluded = linkedSetOf<String>()
        var indexCost = 0L
        fun chargeIndex(amount: Long) {
            indexCost = lanSyncAddLength(indexCost, amount)
            require(indexCost <= metadataBudget.maximumIndexCost) { "SYNC_METADATA_INDEX_BUDGET" }
        }
        var resourceBytes = 0L
        val entities = dataRoot.resolve("entities")
        if (Files.exists(entities, LinkOption.NOFOLLOW_LINKS)) {
            lanSyncSafe(entities, true)
            Files.newDirectoryStream(entities).use { entries -> entries.forEach { directory ->
                val name = directory.fileName.toString()
                val folded = name.lowercase(java.util.Locale.ROOT).removeSuffix(".json")
                val type = name.removeSuffix(".json")
                if (folded in LanSyncScope.schemas) require(name == if (LanSyncScope.isSingleton(folded)) "$folded.json" else folded) { "SYNC_STORAGE_SHAPE" }
                if (type in setOf("memory_commit_journals", "pending_deletions") && Files.isDirectory(directory)) {
                    require(Files.newDirectoryStream(directory).use { !it.iterator().hasNext() }) { "SYNC_PENDING_REPOSITORY_WORK" }
                }
                if (type !in LanSyncScope.schemas) {
                    excluded += type.removeSuffix(".json")
                    chargeIndex(128 + 4L * type.length)
                    return@forEach
                }
                val singleton = LanSyncScope.isSingleton(type)
                require(if (singleton) Files.isRegularFile(directory, LinkOption.NOFOLLOW_LINKS)
                    else Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) { "SYNC_STORAGE_SHAPE" }
                lanSyncSafe(directory, !singleton)
                fun process(file: Path) {
                    require(file.fileName.toString().endsWith(".json")) { "SYNC_UNFINISHED_ENTITY" }
                    require(records.size < 100_000) { "SYNC_RECORD_LIMIT" }
                    val (body, sourceHash) = LanSyncJsonFiles.readEntity(file, budget.maximumRecordBytes, metadataBudget)
                    val id = requireNotNull(LanSyncScope.identity(type, body)) { "SYNC_ENTITY_ID" }
                    val original = LanSyncRecord(type, id, body); LanSyncScope.validateRecord(original, allowLocalWaitingMemory = isolateLocalImages)
                    val relative = dataRoot.relativize(file).toString().replace('\\', '/')
                    require(relative == LanSyncScope.relativePath(original)) { "SYNC_STORAGE_ID" }
                    chargeIndex(768 + 8L * (relative.length + id.length))
                    fun blockRecord() {
                        if (blockedRecords.add(original.key)) chargeIndex(144 + 4L * original.key.length)
                    }
                    val normalized = LanSyncScope.normalize(type, mapResourcesWithPath(body) resource@{ reference, field, path ->
                        if (reference.isBlank() || field != "vibePayload" && reference.startsWith(com.example.chatbar.domain.chat.OMITTED_SAVE_SLOT_IMAGE_PREFIX) ||
                            type == "save_slots" && field != "vibePayload" && (reference.startsWith(com.example.chatbar.domain.chat.SAVE_SLOT_IMAGE_PREFIX) ||
                                reference.startsWith(com.example.chatbar.domain.chat.SAVE_SLOT_AUDIO_PREFIX))) reference else {
                            val kind = if (field == "packageFile") "packages" else if (field == "audioPath") "audio"
                                else if (field == "vibePayload") "payloads" else if (field in setOf("filePath", "filePaths", "path")) "documents" else "images"
                            val resource = if (kind == "payloads") LanSyncVibePayloads.source(dataRoot, reference, scratch)
                            else if (reference.startsWith("asset:")) {
                                val bytes = requireNotNull(assetResource(reference)) { "SYNC_ASSET_UNAVAILABLE" }
                                frozen.resolve("asset-${UUID.randomUUID()}").also { lanSyncAtomicWrite(it, bytes); scratch.own(it) }
                            } else (if (field == "packageFile") dataRoot.resolve("save_slot_packages").resolve(reference) else resolveResource(reference)).also { source ->
                                require(source.toAbsolutePath().normalize().startsWith(dataRoot)) { "SYNC_EXTERNAL_RESOURCE" }
                            }
                            val ownedMessageImage = isolateLocalImages && LanSyncMissingImage.allows(type, path) &&
                                !reference.startsWith("asset:") && resource.startsWith(imageRoot) && resource.normalize() == resource
                            if (ownedMessageImage) {
                                val availability = ownedImageAvailability(resource)
                                val previous = imageAvailability.putIfAbsent(resource, availability)
                                require(previous == null || previous == availability) { "SYNC_SOURCE_CHANGED" }
                                if (previous == null) chargeIndex(192 + 4L * resource.toString().length)
                                if (availability != OwnedImageAvailability.Present) {
                                    val empty = availability is OwnedImageAvailability.Empty
                                    if (empty && previous == null) budget.requireSpace(frozen, 0)
                                    blockRecord()
                                    val relativeImage = relativeResource(resource)
                                    return@resource LanSyncMissingImage.reference(fileMediaId(resource) ?: derivedMediaId(relativeImage),
                                        relativeImage, empty = empty)
                                }
                            }
                            if (field == "packageFile") LanSyncSlotPackages.validate(resource, body, budget)
                            val hash = freeze(resource, frozen, blobs, resources, scratch) { size ->
                                val next = lanSyncAddLength(resourceBytes, size); budget.requireTotal(next); resourceBytes = next
                                chargeIndex(768)
                            }
                            if (kind == "payloads") {
                                LanSyncVibePayloads.validate(requireNotNull(blobs[hash]))
                                if (reference.startsWith(com.example.chatbar.domain.image.NovelAiInlinePayloadStore.PREFIX))
                                    require(hash == reference.removePrefix(com.example.chatbar.domain.image.NovelAiInlinePayloadStore.PREFIX)) { "SYNC_VIBE_PAYLOAD_INVALID" }
                            }
                            LanSyncPostProcess.validateImageHash(original, field, hash)
                            if (checkedResources.add(Triple(kind, hash, original.key))) {
                                chargeIndex(384 + 4L * original.key.length)
                                try { validateResource(kind, requireNotNull(blobs[hash]), original) }
                                catch (failure: LanSyncLocalImageUnsupported) {
                                    if (!isolateLocalImages || kind != "images" || Thread.currentThread().isInterrupted) throw failure
                                    blockRecord()
                                } catch (failure: LanSyncImageContentFailure) {
                                    if (!ownedMessageImage || Thread.currentThread().isInterrupted) throw failure
                                    blockRecord()
                                }
                            }
                            val suffix = if (kind == "payloads") "utf8" else reference.substringAfterLast('.', "bin").lowercase().takeIf {
                                it.matches(Regex("[a-z0-9]{1,8}"))
                            } ?: "bin"
                            val mediaId = fileMediaId(resource) ?: derivedMediaId(if (kind == "payloads") "vibe/$hash"
                                else if (kind == "packages") "package/${original.id}"
                                else if (reference.startsWith("asset:")) reference else relativeResource(resource))
                            "ccb-lan-v1/$kind/$mediaId/$hash/$suffix"
                        }
                    })
                    sourceFiles[relative] = sourceHash
                    records += recordBodies.retain(type, id, normalized)
                }
                if (singleton) process(directory) else Files.newDirectoryStream(directory).use { files ->
                    val sorted = mutableListOf<Path>()
                    files.forEach { path ->
                        require(sorted.size < 100_000 - records.size) { "SYNC_RECORD_LIMIT" }
                        chargeIndex(128 + 4L * path.fileName.toString().length)
                        sorted.add(path)
                    }
                    sorted.sortedBy { it.fileName.toString() }.forEach(::process)
                }
            } }
        }
        imageAvailability.forEach { (resource, availability) ->
            if (availability != OwnedImageAvailability.Present)
                require(ownedImageAvailability(resource) == availability) { "SYNC_SOURCE_CHANGED" }
        }
        val projected = projection.rewrite(records)
        val snapshot = LanSyncSnapshot(deviceId = deviceId, records = projected, resources = resources, excludedTypes = excluded)
        snapshot.validate()
        if (isolateLocalImages) LanSyncLocalCapture.validate(snapshot) else LanSyncScope.validateGraph(snapshot)
        val blockedUnits = if (blockedRecords.isEmpty()) {
            if (isolateLocalImages) LanSyncLocalCapture.blockedUnits(snapshot) else emptySet()
        } else {
            val projectedKeys = records.indices.mapNotNull { index -> projected[index].key.takeIf { records[index].key in blockedRecords } }.toSet()
            snapshot.units().filterValues { unit -> unit.any { it.key in projectedKeys } }.keys.toSet() + LanSyncLocalCapture.blockedUnits(snapshot)
        }
        returned = true
        return LanSyncCapture(snapshot, blobs, sourceFiles, scratch::close, blockedUnits,
            if (blockedUnits.isEmpty()) emptySet() else LanSyncMissingImage.missingUnits(snapshot))
        } finally { if (!returned) scratch.close() }
    }

    private fun relativeResource(path: Path) = dataRoot.relativize(path).toString().replace('\\', '/')

    private fun fileMediaId(path: Path): String? = LAN_MEDIA_FILE.matchEntire(path.fileName.toString())?.groupValues?.get(1)

    private fun derivedMediaId(identity: String) = UUID.nameUUIDFromBytes(identity.toByteArray(Charsets.UTF_8)).toString()

    private sealed interface OwnedImageAvailability {
        data object Present : OwnedImageAvailability
        data object Missing : OwnedImageAvailability
        data class Empty(val fileKey: Any?, val modifiedAt: FileTime, val createdAt: FileTime) : OwnedImageAvailability
    }

    private fun ownedImageAvailability(source: Path): OwnedImageAvailability {
        if (!source.isAbsolute || source.normalize() != source || source == imageRoot || !source.startsWith(imageRoot) ||
            Thread.currentThread().isInterrupted) return OwnedImageAvailability.Present
        fun attributes(path: Path): BasicFileAttributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        fun absent(path: Path): Boolean = try { attributes(path); false } catch (_: NoSuchFileException) { true }
        val before = try { attributes(source) } catch (_: NoSuchFileException) { null }
        if (before != null) {
            if (!before.isRegularFile || before.size() != 0L) return OwnedImageAvailability.Present
            lanSyncSafe(source)
            Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS).use { require(it.read() == -1) { "SYNC_SOURCE_CHANGED" } }
            val after = attributes(source)
            fun stamp(attrs: BasicFileAttributes) = OwnedImageAvailability.Empty(attrs.fileKey(), attrs.lastModifiedTime(), attrs.creationTime())
            require(after.isRegularFile && after.size() == 0L && stamp(before) == stamp(after) &&
                !Thread.currentThread().isInterrupted) { "SYNC_SOURCE_CHANGED" }
            return stamp(after)
        }
        // An absent leaf alone cannot distinguish a real missing file from a link or a wrong parent.
        var path = dataRoot
        dataRoot.relativize(source).forEach { name ->
            path = path.resolve(name)
            if (absent(path)) return if (Thread.currentThread().isInterrupted) OwnedImageAvailability.Present else OwnedImageAvailability.Missing
            lanSyncSafe(path, directory = path != source)
        }
        return OwnedImageAvailability.Present
    }

    private fun freeze(source: Path, frozen: Path, blobs: MutableMap<String, Path>, resources: MutableMap<String, Long>, scratch: LanSyncScratch,
        acceptResource: (Long) -> Unit): String {
        lanSyncSafe(source); val before = Files.readAttributes(source, java.nio.file.attribute.BasicFileAttributes::class.java)
        budget.requireResource(before.size())
        budget.requireSpace(frozen, before.size())
        val part = frozen.resolve("blob-${UUID.randomUUID()}")
        val hash = copyHash(source, part, before.size(), scratch::own)
        val after = Files.readAttributes(source, java.nio.file.attribute.BasicFileAttributes::class.java)
        require(before.fileKey() == after.fileKey() && before.size() == after.size() && before.lastModifiedTime() == after.lastModifiedTime()) { "SYNC_SOURCE_CHANGED" }
        if (hash !in blobs) {
            acceptResource(before.size())
            blobs[hash] = resourceStore.retain(part, hash, before.size()); resources[hash] = before.size()
        }
        scratch.remove(part)
        return hash
    }

    /** Prepares a durable local journal before changing any entity. Media are immutable additions. */
    fun apply(plan: LanSyncPlan, expected: Map<String, String>, deviceId: String, blobs: Map<String, Path>,
        projection: LanSyncProjection = LanSyncProjection(), restoreLocalFields: Map<String, JsonObject> = emptyMap(),
        expectedSourceFiles: Map<String, String>? = null, isolateLocalImages: Boolean = false) {
        plan.snapshot.validate()
        require(restoreLocalFields.keys.all { key -> plan.snapshot.records.any { it.key == key } }) { "SYNC_RECOVERY_LOCAL_FIELDS" }
        restoreLocalFields.forEach { (key, value) ->
            val type = key.substringBefore('/')
            val allowed = if (type == LanSyncStudioCurrent.DRAFT) setOf("aiDesignModelId", "selectedModel", "followDefaultNovelAiImageModel")
                else LanSyncScope.retainedLocalFields(type)
            require(value.keys.all(allowed::contains)) { "SYNC_RECOVERY_LOCAL_FIELDS" }
        }
        val current = capture(deviceId, projection, isolateLocalImages)
        try {
        if (isolateLocalImages) {
            LanSyncLocalCapture.requireRetained(current.snapshot, plan.snapshot)
            LanSyncLocalCapture.validate(plan.snapshot)
        } else LanSyncScope.validateGraph(plan.snapshot)
        require(current.snapshot.hashes() == expected) { "SYNC_LOCAL_CHANGED_REVIEW_AGAIN" }
        requireRetainedUnits(current, plan.snapshot, isolateLocalImages)
        require(expectedSourceFiles == null || current.sourceFiles == expectedSourceFiles) { "SYNC_GROUP_NATIVE_SOURCE_CHANGED" }
        val transaction = stateRoot.resolve("transaction-${plan.transaction.also { require(it.matches(Regex("[a-f0-9-]{36}"))) }}")
        require(!Files.exists(transaction, LinkOption.NOFOLLOW_LINKS)) { "SYNC_TRANSACTION_ALREADY_PREPARED" }
        recovery.protect(dataRoot, current, plan, projection)
        Files.createDirectory(transaction)
        val entries = mutableListOf<LanSyncJournalEntry>()
        fun stage(relative: String, body: JsonObject?) {
            require(entries.size < MAX_JOURNAL_ENTRIES) { "SYNC_JOURNAL_DAMAGED" }
            val index = entries.size
            val path = target(relative)
            val old = if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) lanSyncRead(path, budget.maximumRecordBytes) else null
            old?.let { lanSyncAtomicWrite(transaction.resolve("$index.old"), it) }
            val prepared = body?.let {
                transaction.resolve("$index.new").also { file ->
                    LanSyncJsonFiles.write(file, JsonObject.serializer(), it)
                    require(Files.size(file) <= budget.maximumRecordBytes) { "SYNC_FILE_LIMIT" }
                    metadataBudget.validate(file)
                }
            }
            entries += LanSyncJournalEntry(relative, old?.let(::lanSyncHash),
                prepared?.let { LanSyncResourceStore.hashFile(it, Files.size(it)) }, index)
        }
        val checkedResources = hashSetOf<Triple<String, String, String>>()
        val localRecords = projection.rewrite(plan.snapshot.records, toLocal = true)
        val desired = plan.snapshot.records.zip(localRecords).associate { (wire, local) ->
            LanSyncScope.relativePath(local) to (wire to local)
        }
        val currentRecords = current.snapshot.records.associateBy { it.key }
        val studioChanged = current.snapshot.hashes()[LanSyncStudioCurrent.UNIT] != plan.snapshot.hashes()[LanSyncStudioCurrent.UNIT]
        desired.forEach { (relative, pair) ->
            val (wire, local) = pair
            val existing = currentRecords[wire.key]
            // A history-only edit can otherwise retain the old current path while publishing
            // an equivalent incoming journal path. Native owners require their exact pair.
            if (existing?.comparisonBody() == wire.comparisonBody() && !(studioChanged && wire.type in LanSyncStudioCurrent.types)) return@forEach
            val materialized = mapResources(local.body) { reference, field ->
                require(!LanSyncMissingImage.isMarker(reference)) { LanSyncMissingImage.CODE }
                if (!reference.startsWith("ccb-lan-v1/")) reference else {
                    val parts = reference.split('/')
                    require(parts.size == 5 && parts[1] in setOf("images", "audio", "documents", "packages", "payloads") && parts[2].matches(Regex("[a-f0-9-]{36}")) &&
                        parts[3].matches(Regex("[a-f0-9]{64}")) && parts[4].matches(Regex("[a-z0-9]{1,8}"))) { "SYNC_RESOURCE_REFERENCE" }
                    val source = requireNotNull(blobs[parts[3]]) { "SYNC_RESOURCE_MISSING" }
                    val size = requireNotNull(plan.snapshot.resources[parts[3]]) { "SYNC_RESOURCE_MANIFEST" }
                    require(hashFile(source, size) == parts[3]) { "SYNC_RESOURCE_DAMAGED" }
                    if (checkedResources.add(Triple(parts[1], parts[3], wire.key))) validateResource(parts[1], source, wire)
                    if (parts[1] == "audio") {
                        audioResource(requireNotNull(local.text("sessionId")), local.id, parts[3], source)
                    } else if (parts[1] == "payloads") {
                        LanSyncVibePayloads.retain(dataRoot, source, parts[3])
                    } else {
                        val packageSource = if (parts[1] == "packages") {
                            val ref = requireNotNull(local.body["packageRef"]).jsonObject
                            // Validate against the retained source envelope before choosing a new library filename.
                            val nested = java.util.zip.ZipFile(source.toFile()).use { zip ->
                                val entry = requireNotNull(zip.getEntry("manifest.json")); require(entry.size in 1..budget.maximumRecordBytes.toLong())
                                val raw = zip.getInputStream(entry).use { it.readBytes() }
                                lanSyncJson.parseToJsonElement(lanSyncUtf8(raw)).jsonObject
                            }
                            val sourceId = nested.getValue("id").jsonPrimitive.content
                            val filename = if (local.id != sourceId) "${local.id}.cbsave" else "lan-${parts[2]}-${parts[3]}.cbsave"
                            val library = JsonObject(local.body + ("packageRef" to JsonObject(ref + ("fileName" to JsonPrimitive(filename)))))
                            LanSyncSlotPackages.validate(source, library, budget)
                            filename
                        } else null
                        val target = if (packageSource != null) dataRoot.resolve("save_slot_packages").resolve(packageSource)
                            else dataRoot.resolve(if (field == "coverImage") "images/character-covers" else parts[1]).resolve("lan-${parts[2]}-${parts[3]}.${parts[4]}")
                        Files.createDirectories(target.parent); lanSyncSafe(target.parent, true)
                        LanSyncBlobs.publish(source, target, size, parts[3], stateRoot)
                        if (packageSource != null) target.fileName.toString() else resourceReference(parts[1], target)
                    }
                }
            }
            val retainedFields = LanSyncScope.retainedLocalFields(wire.type)
            val retainedBody = existing?.takeIf { retainedFields.isNotEmpty() }?.let {
                val (original, rawHash) = LanSyncJsonFiles.readEntity(dataRoot.resolve(relative), budget.maximumRecordBytes, metadataBudget)
                require(rawHash == current.sourceFiles[relative]) { "SYNC_LOCAL_CHANGED_REVIEW_AGAIN" }
                JsonObject(materialized + original.filterKeys { it in retainedFields })
            } ?: restoreLocalFields[wire.key]?.let { JsonObject(materialized + it.filterKeys(retainedFields::contains)) } ?: materialized
            val localBody = if (wire.type in LanSyncStudioCurrent.types) {
                val path = dataRoot.resolve("entities/${LanSyncStudioCurrent.DRAFT}.json")
                val localDraft = if (Files.exists(path, LinkOption.NOFOLLOW_LINKS))
                    LanSyncJsonFiles.readEntity(path, budget.maximumRecordBytes, metadataBudget).first
                    else restoreLocalFields["${LanSyncStudioCurrent.DRAFT}/singleton"]
                LanSyncStudioCurrent.restoreLocal(wire.type, retainedBody, localDraft)
            } else retainedBody
            LanSyncScope.validateRecord(LanSyncRecord(local.type, local.id, localBody))
            stage(relative, localBody)
        }
        current.sourceFiles.keys.filter { it !in desired }.forEach { stage(it, null) }
        // Derived indexes belong to the local repository. Invalidating them preserves message order keys.
        val changedSessions = (current.snapshot.units().keys + plan.snapshot.units().keys).filter {
            it.startsWith("conversation/") && current.snapshot.hashes()[it] != plan.snapshot.hashes()[it]
        }.map { it.removePrefix("conversation/") }
        changedSessions.forEach { id -> listOf("chat_message_indexes", "chat_message_order_backups").forEach { type ->
            val relative = "entities/$type/$id.json"
            if (Files.exists(target(relative), LinkOption.NOFOLLOW_LINKS)) stage(relative, null)
        } }
        val journal = LanSyncJournal(plan.transaction, entries)
        validateJournal(journal)
        val journalFile = transaction.resolve("journal.json")
        LanSyncJsonFiles.write(journalFile, LanSyncJournal.serializer(), journal)
        // This marker is the only recovery authority; earlier preparation is inert evidence.
        lanSyncAtomicWrite(transaction.resolve("authorized"), LanSyncResourceStore.hashFile(journalFile, Files.size(journalFile)).toByteArray())
        observeJournal("AUTHORIZED", -1)
        recoverTransaction(transaction)
        } finally { current.close() }
    }

    private fun requireRetainedUnits(current: LanSyncCapture, target: LanSyncSnapshot, isolateLocalImages: Boolean) {
        if (isolateLocalImages) LanSyncMissingImage.requireRetained(current.snapshot, target)
        if (current.blockedResourceUnits.isEmpty()) return
        val before = current.snapshot.hashes()
        val after = target.hashes()
        require(current.blockedResourceUnits.all { before[it] == after[it] }) { "SYNC_GROUP_LOCAL_RESOURCE_BLOCKED" }
    }

    fun recover() {
        Files.newDirectoryStream(stateRoot, "transaction-*").use { dirs -> dirs.sorted().forEach { transaction ->
            lanSyncSafe(transaction, true)
            if (Files.exists(transaction.resolve("authorized"), LinkOption.NOFOLLOW_LINKS) &&
                !Files.exists(transaction.resolve("applied"), LinkOption.NOFOLLOW_LINKS)) recoverTransaction(transaction)
        } }
        Files.newDirectoryStream(stateRoot, "restore-intent-*.json").use { paths -> paths.forEach { path ->
            val revision = requireNotNull(LanSyncJsonFiles.read(path, LanSyncRestoreRevision.serializer()))
            require(revision.revision.matches(Regex("[a-f0-9-]{36}")) && path.fileName.toString() == "restore-intent-${revision.revision}.json") { "SYNC_RECOVERY_REVISION" }
            if (applied(revision.revision)) finishRecoveryRevision(path, revision)
            else require(!revision.applied) { "SYNC_RECOVERY_REVISION" }
        } }
    }

    /** Shutdown source-only inventory. It never completes WAL or changes user/restore files. */
    fun requireSettledForSourceOnly() {
        Files.newDirectoryStream(stateRoot, "transaction-*").use { paths -> paths.forEach { transaction ->
            lanSyncSafe(transaction, true)
            val id = transaction.fileName.toString().removePrefix("transaction-")
            require(id.matches(Regex("[a-f0-9-]{36}"))) { "SYNC_GROUP_SOURCE_RECOVERY_REQUIRED" }
            val authorized = transaction.resolve("authorized"); val applied = transaction.resolve("applied")
            val hasAuthorization = Files.exists(authorized, LinkOption.NOFOLLOW_LINKS)
            val hasApplied = Files.exists(applied, LinkOption.NOFOLLOW_LINKS)
            require(hasAuthorization == hasApplied) { "SYNC_GROUP_SOURCE_RECOVERY_REQUIRED" }
            if (hasAuthorization) {
                require(lanSyncUtf8(lanSyncRead(authorized, 128)).matches(Regex("[a-f0-9]{64}")) &&
                    lanSyncUtf8(lanSyncRead(applied, 128)) == id) { "SYNC_GROUP_SOURCE_RECOVERY_REQUIRED" }
            }
        } }
        Files.newDirectoryStream(stateRoot, "restore-intent-*.json").use { paths -> paths.forEach { path ->
            metadataBudget.validate(path)
            val revision = requireNotNull(LanSyncJsonFiles.read(path, LanSyncRestoreRevision.serializer())) { "SYNC_GROUP_SOURCE_RECOVERY_REQUIRED" }
            require(revision.revision.matches(Regex("[a-f0-9-]{36}")) && path.fileName.toString() == "restore-intent-${revision.revision}.json" &&
                revision.applied == applied(revision.revision)) { "SYNC_GROUP_SOURCE_RECOVERY_REQUIRED" }
        } }
    }

    fun applied(transaction: String): Boolean = Files.exists(stateRoot.resolve("transaction-$transaction/applied"), LinkOption.NOFOLLOW_LINKS)
    internal fun verifiedApplied(transactionId: String): Boolean {
        require(transactionId.matches(Regex("[a-f0-9-]{36}"))) { "SYNC_TRANSACTION_ID" }
        if (!applied(transactionId)) return false
        val transaction = stateRoot.resolve("transaction-$transactionId")
        lanSyncSafe(transaction, true)
        val journal = readAuthorizedJournal(transaction)
        require(lanSyncUtf8(lanSyncRead(transaction.resolve("applied"), 128)) == journal.transaction) { "SYNC_JOURNAL_DAMAGED" }
        return true
    }
    internal fun authorized(transaction: String): Boolean {
        require(transaction.matches(Regex("[a-f0-9-]{36}"))) { "SYNC_TRANSACTION_ID" }
        return Files.exists(stateRoot.resolve("transaction-$transaction/authorized"), LinkOption.NOFOLLOW_LINKS)
    }

    /** The caller already authenticated the native intent and owns exclusive data admission. */
    internal fun finishAuthorizedApply(transactionId: String): Boolean {
        if (verifiedApplied(transactionId)) return true
        if (!authorized(transactionId)) return false
        val transaction = stateRoot.resolve("transaction-$transactionId")
        lanSyncSafe(transaction, true)
        recoverTransaction(transaction)
        return verifiedApplied(transactionId)
    }

    /** Exact post-apply raw manifest, derived from authorized WAL rather than a later mutable capture. */
    internal fun appliedSourceFiles(transactionId: String, before: Map<String, String>): Map<String, String>? {
        require(transactionId.matches(Regex("[a-f0-9-]{36}"))) { "SYNC_TRANSACTION_ID" }
        if (!applied(transactionId)) return null
        val transaction = stateRoot.resolve("transaction-$transactionId"); lanSyncSafe(transaction, true)
        val journal = readAuthorizedJournal(transaction)
        val result = before.toMutableMap()
        journal.entries.forEach { entry ->
            val parts = entry.path.split('/')
            val derivedIndex = parts.size == 3 && parts[0] == "entities" &&
                parts[1] in setOf("chat_message_indexes", "chat_message_order_backups") && parts[2].length > 5 && parts[2].endsWith(".json")
            if (derivedIndex) {
                require(entry.oldHash != null && entry.newHash == null && entry.path !in before) { "SYNC_JOURNAL_DAMAGED" }
                return@forEach
            }
            val singleton = parts.size == 2 && parts[0] == "entities" && parts[1].endsWith(".json") &&
                parts[1].removeSuffix(".json").let { it in LanSyncScope.schemas && LanSyncScope.isSingleton(it) }
            val entity = parts.size == 3 && parts[0] == "entities" && parts[1] in LanSyncScope.schemas &&
                !LanSyncScope.isSingleton(parts[1]) && parts[2].length > 5 && parts[2].endsWith(".json")
            require(singleton || entity) { "SYNC_JOURNAL_DAMAGED" }
            require(before[entry.path] == entry.oldHash) { "SYNC_JOURNAL_SOURCE_CHANGED" }
            if (entry.newHash == null) result.remove(entry.path) else result[entry.path] = entry.newHash
        }
        return result.toMap()
    }

    /** Called only after a newer bilateral completion. Preserve the receipt; release old payloads. */
    fun retire(transactionId: String) {
        require(transactionId.matches(Regex("[a-f0-9-]{36}")))
        val transaction = stateRoot.resolve("transaction-$transactionId")
        if (!applied(transactionId) || Files.exists(transaction.resolve("retired"))) return
        val journal = readAuthorizedJournal(transaction)
        val payloads = journal.entries.flatMap { entry -> listOfNotNull(
            entry.oldHash?.let { transaction.resolve("${entry.index}.old") to it },
            entry.newHash?.let { transaction.resolve("${entry.index}.new") to it }) }
        payloads.forEach { (path, hash) -> require(lanSyncHash(lanSyncRead(path, budget.maximumRecordBytes)) == hash) { "SYNC_JOURNAL_DAMAGED" } }
        lanSyncAtomicWrite(transaction.resolve("retired"), transactionId.toByteArray())
        payloads.forEach { (path, _) -> Files.delete(path) }
    }

    private fun recoverTransaction(transaction: Path) {
        val journal = readAuthorizedJournal(transaction)
        // Validate the entire recovery authority before the first entity changes.
        journal.entries.forEach { entry ->
            require(entry.index in journal.entries.indices)
            val path = target(entry.path)
            entry.oldHash?.let { require(lanSyncHash(lanSyncRead(transaction.resolve("${entry.index}.old"), budget.maximumRecordBytes)) == it) { "SYNC_JOURNAL_DAMAGED" } }
            entry.newHash?.let { require(lanSyncHash(lanSyncRead(transaction.resolve("${entry.index}.new"), budget.maximumRecordBytes)) == it) { "SYNC_JOURNAL_DAMAGED" } }
            val current = if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) lanSyncHash(lanSyncRead(path, budget.maximumRecordBytes)) else null
            require(current == entry.oldHash || current == entry.newHash) { "SYNC_FOREIGN_CHANGE_RECOVERY_REFUSED" }
        }
        journal.entries.forEach { entry ->
            val path = target(entry.path)
            val old = entry.oldHash?.let { lanSyncRead(transaction.resolve("${entry.index}.old"), budget.maximumRecordBytes).also { raw -> require(lanSyncHash(raw) == it) } }
            val next = entry.newHash?.let { lanSyncRead(transaction.resolve("${entry.index}.new"), budget.maximumRecordBytes).also { raw -> require(lanSyncHash(raw) == it) } }
            val current = if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) lanSyncHash(lanSyncRead(path, budget.maximumRecordBytes)) else null
            require(current == entry.oldHash || current == entry.newHash) { "SYNC_FOREIGN_CHANGE_RECOVERY_REFUSED" }
            if (current != entry.newHash) {
                if (next == null) Files.delete(path) else lanSyncAtomicWrite(path, next)
            }
            observeJournal("ENTRY", entry.index)
        }
        lanSyncAtomicWrite(transaction.resolve("applied"), journal.transaction.toByteArray(Charsets.UTF_8))
    }

    private fun readAuthorizedJournal(transaction: Path): LanSyncJournal {
        val authorized = lanSyncUtf8(lanSyncRead(transaction.resolve("authorized"), 128))
        require(JOURNAL_HASH.matches(authorized)) { "SYNC_JOURNAL_DAMAGED" }
        val journal = try {
            requireNotNull(LanSyncJsonFiles.read(transaction.resolve("journal.json"), LanSyncJournal.serializer(), authorized)) {
                "SYNC_JOURNAL_DAMAGED"
            }
        } catch (failure: IllegalArgumentException) {
            if (failure.message == "SYNC_METADATA_DAMAGED") throw IllegalArgumentException("SYNC_JOURNAL_DAMAGED", failure)
            throw failure
        }
        require(transaction.fileName.toString() == "transaction-${journal.transaction}") { "SYNC_JOURNAL_DAMAGED" }
        validateJournal(journal)
        return journal
    }

    /** A WAL contains bounded control rows. An entity body window does not limit its authorized history. */
    private fun validateJournal(journal: LanSyncJournal) {
        require(journal.entries.size <= MAX_JOURNAL_ENTRIES) { "SYNC_JOURNAL_DAMAGED" }
        val paths = hashSetOf<String>()
        journal.entries.forEachIndexed { index, entry ->
            require(entry.index == index && paths.add(entry.path) && entry.oldHash?.let(JOURNAL_HASH::matches) != false &&
                entry.newHash?.let(JOURNAL_HASH::matches) != false) { "SYNC_JOURNAL_DAMAGED" }
            target(entry.path)
        }
    }

    private fun target(relative: String): Path {
        val parts = relative.split('/')
        val singleton = parts.size == 2 && parts[1].endsWith(".json") &&
            parts[1].removeSuffix(".json").let { it in LanSyncScope.schemas && LanSyncScope.isSingleton(it) }
        val entity = parts.size == 3 && !LanSyncScope.isSingleton(parts[1]) &&
            parts[1] in (LanSyncScope.schemas.keys + setOf("chat_message_indexes", "chat_message_order_backups")) && parts[2].endsWith(".json")
        require(parts[0] == "entities" && (singleton || entity) &&
            parts.all { part -> part.isNotEmpty() && part.none { it == '\\' || it == ':' || it.code < 32 } && part != "." && part != ".." }) { "SYNC_TARGET_PATH" }
        val path = dataRoot.resolve(relative).normalize(); require(path.startsWith(dataRoot))
        return path
    }

    companion object {
        const val MAX_RECORD = 8 * 1024 * 1024
        private val LAN_MEDIA_FILE = Regex("lan-([a-f0-9-]{36})-[a-f0-9]{64}\\.[a-z0-9]{1,8}")
        /** Mirrors the existing backup registry's contextual path recognition. */
        fun mapResources(body: JsonObject, transform: (String, String) -> String): JsonObject =
            mapResourcesWithPath(body) { reference, field, _ -> transform(reference, field) }

        internal fun mapResourcesWithPath(body: JsonObject, transform: (String, String, List<String>) -> String): JsonObject {
            fun visit(value: JsonElement, fields: List<String>): JsonElement {
                require(fields.size <= 64) { "SYNC_JSON_DEPTH" }
                if (fields.any { it in setOf("extensions", "metadata", "customParams") }) return value
                return when (value) {
                    is JsonObject -> JsonObject(value.toSortedMap().mapValues { (key, child) -> visit(child, fields + key) })
                    is JsonArray -> JsonArray(value.map { visit(it, fields) })
                    is JsonPrimitive -> {
                        val field = fields.lastOrNull()
                        val packageFile = fields == listOf("packageRef", "fileName")
                        val serviceArtwork = field == "coverImage" && fields.dropLast(1).lastOrNull() in setOf("fishAudioVoice", "voice")
                        val vibe = field == "encodedVibe" && "vibes" in fields
                        val studioImage = field == "path" && (fields.dropLast(1).lastOrNull() == "images" ||
                            fields.any { it in setOf("imageGuidance", "guidance") } && fields.dropLast(1).lastOrNull() in setOf("asset", "baseImage", "maskImage"))
                        if (value.isString && (field in LanSyncScope.resources || packageFile || vibe) && !serviceArtwork)
                            JsonPrimitive(transform(value.content, when { packageFile -> "packageFile"; vibe -> "vibePayload"; studioImage -> "imagePath"; else -> field!! }, fields)) else value
                    }
                    else -> value
                }
            }
            return visit(body, emptyList()).jsonObject
        }
        fun hashFile(path: Path, length: Long): String {
            lanSyncSafe(path); require(Files.size(path) == length && length > 0)
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
                val buffer = ByteArray(64 * 1024); var count = 0L
                while (true) { val n = input.read(buffer); if (n < 0) break; count = lanSyncAddLength(count, n.toLong()); require(count <= length); digest.update(buffer, 0, n) }
                require(count == length)
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
        internal fun copyHash(source: Path, target: Path, length: Long, onCreated: (Path) -> Unit = {}): String {
            lanSyncSafe(source); require(Files.size(source) == length)
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS).use { input ->
                java.nio.channels.FileChannel.open(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
                    onCreated(target)
                    val buffer = ByteArray(64 * 1024); var count = 0L
                    while (true) { val n = input.read(buffer); if (n < 0) break; count = lanSyncAddLength(count, n.toLong()); require(count <= length); digest.update(buffer, 0, n)
                        val block = java.nio.ByteBuffer.wrap(buffer, 0, n); while (block.hasRemaining()) channel.write(block) }
                    require(count == length); channel.force(true)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

private const val MAX_JOURNAL_ENTRIES = 300_000
private val JOURNAL_HASH = Regex("[a-f0-9]{64}")

@Serializable internal data class LanSyncJournal(val transaction: String,
    @Serializable(with = LanSyncJournalEntriesSerializer::class) val entries: List<LanSyncJournalEntry>)
@Serializable internal data class LanSyncJournalEntry(val path: String, val oldHash: String?, val newHash: String?, val index: Int)

@OptIn(ExperimentalSerializationApi::class)
private object LanSyncJournalEntriesSerializer : KSerializer<List<LanSyncJournalEntry>> {
    private val entry = LanSyncJournalEntry.serializer()
    private val delegate = ListSerializer(entry)
    override val descriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: List<LanSyncJournalEntry>) = delegate.serialize(encoder, value)
    override fun deserialize(decoder: Decoder): List<LanSyncJournalEntry> = decoder.decodeStructure(descriptor) {
        val entries = mutableListOf<LanSyncJournalEntry>()
        if (decodeSequentially()) {
            val count = decodeCollectionSize(descriptor)
            require(count in 0..MAX_JOURNAL_ENTRIES) { "SYNC_JOURNAL_DAMAGED" }
            repeat(count) { entries += decodeSerializableElement(descriptor, it, entry) }
        } else while (true) {
            val index = decodeElementIndex(descriptor)
            if (index == CompositeDecoder.DECODE_DONE) break
            require(index == entries.size && index < MAX_JOURNAL_ENTRIES) { "SYNC_JOURNAL_DAMAGED" }
            entries += decodeSerializableElement(descriptor, index, entry)
        }
        entries
    }
}
