package com.example.chatbar.domain.lanSync

import com.example.chatbar.data.local.entity.CharacterCard
import com.example.chatbar.data.local.entity.ChatDraft
import com.example.chatbar.domain.syncStore.*
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.Base64
import kotlin.test.*

/** Real Workspace WAL/recovery with synthetic protected control; not DPAPI/Keystore or app lifecycle acceptance. */
class LanSyncGroupNativeApplyOwnerTest {
    private class Node(val root: Path, observeJournal: (String, Int) -> Unit = { _, _ -> }) {
        val f = LanSyncGroupNativePlannerTest.Fixture(root, observeJournal)
        val control = Files.createDirectory(root.resolve("native-control"))
        fun owner(workspaceOwner: LanSyncWorkspace = f.workspace, observe: (String) -> Unit = {}) = LanSyncGroupNativeApplyOwner(control, workspaceOwner, f.source.ledger.trustAnchor,
            Base64.getEncoder().encodeToString(f.source.owner.certificate.encoded), LanSyncProjection(), { f.custody().ledger() }, f::view,
            { it.reversedArray() }, { it.reversedArray() }, observe)
        init { owner().initializeNewEnrollment() }
        fun plan() = f.plan(owner().state().units)
        fun localCard(id: String, name: String, updatedAt: Long = 1) = LanSyncJsonFiles.write(f.target.resolve("entities/character_cards/$id.json"),
            CharacterCard.serializer(), CharacterCard(id, name, createdAt = 1, updatedAt = updatedAt))
        fun readCard(id: String) = requireNotNull(LanSyncJsonFiles.read(f.target.resolve("entities/character_cards/$id.json"), CharacterCard.serializer()))
    }
    private fun withNode(observeJournal: (String, Int) -> Unit = { _, _ -> }, work: (Node) -> Unit) {
        val root = Files.createTempDirectory("synthetic-native-group-control-").toRealPath()
        try { work(Node(root, observeJournal)) } finally { check(root.toFile().deleteRecursively()) }
    }
    @Test fun restrictedTargetsKeepHeldDataAndReceiptsWhileIndependentIncomingContentReallyApplies() = withNode { n ->
        val a = "character_cards/a"; val b = "character_cards/b"; val f = n.f
        f.card("a", "held"); f.card("b", "independent"); val version = f.publish(setOf(a, b))
        val restricted = LanSyncGroupNativePlanner.restrict(n.plan(), setOf(a))
        assertEquals(setOf(b), restricted.advances.keys); assertEquals(setOf(b), restricted.plan.snapshot.units().keys)
        val receipt = requireNotNull(n.owner().apply(restricted))
        assertEquals(setOf(b), receipt.advancedUnits); assertFalse(a in n.owner().state().units)
        assertEquals(setOf(version.reference()), n.owner().state().units.getValue(b).frontiers)
        assertFalse(Files.exists(f.target.resolve("entities/character_cards/a.json"))); assertEquals("independent", n.readCard("b").name)
        val allHeld = LanSyncGroupNativePlanner.restrict(n.plan(), setOf(a))
        assertTrue(allHeld.advances.isEmpty()); assertEquals(allHeld.before.hashes(), allHeld.plan.snapshot.hashes())
        val sequence = n.owner().state().completedSequence; assertNull(n.owner().apply(allHeld))
        assertEquals(sequence, n.owner().state().completedSequence)
    }
    @Test fun restrictionKeepsAnEntireSharedMediaComponentOutOfTheNativeTarget() = withNode { n ->
        val f = n.f; val units = setOf("character_cards/a", "character_cards/b", "character_cards/c")
        val image = f.source.data.resolve("images/shared.png"); Files.createDirectories(image.parent)
        Files.write(image, Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="))
        for (id in listOf("a", "b")) {
            val path = f.source.data.resolve("entities/character_cards/$id.json"); Files.createDirectories(path.parent)
            LanSyncJsonFiles.write(path, CharacterCard.serializer(), CharacterCard(id, id, avatar = image.toString(), createdAt = 1, updatedAt = 1))
        }
        f.card("c", "independent"); f.publish(units)
        val restricted = LanSyncGroupNativePlanner.restrict(n.plan(), setOf("character_cards/a"))
        assertEquals(setOf("character_cards/c"), restricted.advances.keys)
        assertEquals(setOf("character_cards/c"), restricted.plan.snapshot.units().keys); assertTrue(restricted.plan.snapshot.resources.isEmpty())
        assertEquals(setOf("character_cards/c"), requireNotNull(n.owner().apply(restricted)).advancedUnits)
        assertFalse(Files.exists(f.target.resolve("entities/character_cards/a.json")))
        assertFalse(Files.exists(f.target.resolve("entities/character_cards/b.json")))
    }

    @Test fun perUnitNativeReceiptsPreserveAnUnsignedLocalDeletionAcrossIndependentApplyAndRepeat() = withNode { n ->
        val a = "character_cards/a"; val b = "character_cards/b"; val f = n.f
        f.card("a", "原角色"); val first = f.publish(setOf(a)); n.owner().apply(n.plan())
        Files.delete(f.target.resolve("entities/character_cards/a.json"))
        f.card("a", "收到的新内容"); f.card("b", "独立角色"); val next = f.publish(setOf(a, b))
        val plan = n.plan(); val receipt = requireNotNull(n.owner().apply(plan))
        assertEquals(setOf(b), receipt.advancedUnits)
        assertEquals(setOf(first.reference()), n.owner().state().units.getValue(a).frontiers)
        assertEquals(setOf(next.reference()), n.owner().state().units.getValue(b).frontiers)
        assertEquals(receipt, n.owner().apply(plan)); assertEquals(2L, n.owner().state().completedSequence)
        assertFalse(Files.exists(f.target.resolve("entities/character_cards/a.json")))
        assertEquals(LanSyncGroupNativeStage.LOCAL_REDUCTION_REVIEW, n.plan().units.getValue(a).stage)
    }

    @Test fun aLostControlReceiptAfterNativeApplyAdvancesExactUnitsWithoutOverwritingLaterLocalEdits() = withNode { n ->
        val a = "character_cards/a"; val f = n.f
        f.card("a", "原角色"); f.publish(setOf(a)); n.owner().apply(n.plan())
        f.card("a", "收到的新内容"); val next = f.publish(setOf(a)); val plan = n.plan()
        assertFailsWith<IOException> { n.owner { if (it == "NATIVE_DATA_APPLIED") throw IOException("SYNTHETIC_CONTROL_RECEIPT_LOSS") }.apply(plan) }
        assertEquals(plan.plan.transaction, n.owner().state().pendingTransaction)
        assertEquals("收到的新内容", n.readCard("a").name)
        n.localCard("a", "随后本机编辑")
        val recovered = n.owner().recover()
        assertNull(recovered.pendingTransaction); assertEquals(setOf(next.reference()), recovered.units.getValue(a).frontiers)
        assertEquals("随后本机编辑", n.readCard("a").name)
        assertEquals(LanSyncGroupNativeStage.LOCAL_PROPOSAL, n.plan().units.getValue(a).stage)
        assertEquals(setOf(a), requireNotNull(n.owner().apply(plan)).advancedUnits)
        assertEquals("随后本机编辑", n.readCard("a").name)
        val preimage = f.workspace.recovery.list().single { it.targetBinding == lanSyncHash(kotlinx.serialization.json.JsonObject(plan.plan.snapshot.hashes().mapValues { row -> kotlinx.serialization.json.JsonPrimitive(row.value) })) }
        f.workspace.recovery.verify(preimage)
        assertTrue(f.workspace.recovery.snapshot(preimage).records.any { it.text("name") == "原角色" })
    }

    /** Same-JVM object reconstruction only; no Memory WAITING, process crash, device or network claim. */
    @Test fun newWorkspaceAndNativeOwnerRecoverAnAppliedWriteWithoutReplayingLaterEdits() {
        val retained = System.getenv("CCB_NATIVE_REOPEN_EVIDENCE_ROOT")?.let { value ->
            val candidate = Path.of(value).toAbsolutePath().normalize()
            val runner = Path.of(requireNotNull(System.getenv("RUNNER_TEMP"))).toRealPath()
            require(candidate.fileName.toString() == "case" && candidate.parent.toRealPath() == runner.resolve("native-owner-reopen-proof"))
            Files.createDirectory(candidate).toRealPath()
        }
        val root = retained ?: Files.createTempDirectory("synthetic-native-fresh-owner-").toRealPath()
        var completed = false
        try {
            val n = Node(root); val f = n.f; val unit = "character_cards/a"
            fun phase(name: String, state: LanSyncGroupNativeState? = null) {
                val fields = linkedMapOf<String, kotlinx.serialization.json.JsonElement>(
                    "phase" to kotlinx.serialization.json.JsonPrimitive(name))
                state?.let {
                    fields["completedSequence"] = kotlinx.serialization.json.JsonPrimitive(it.completedSequence)
                    fields["pendingTransaction"] = it.pendingTransaction?.let { value -> kotlinx.serialization.json.JsonPrimitive(value) } ?: kotlinx.serialization.json.JsonNull
                    fields["units"] = kotlinx.serialization.json.JsonObject(it.units.mapValues { (_, value) ->
                        kotlinx.serialization.json.JsonObject(mapOf(
                            "valueHash" to (value.valueHash?.let { hash -> kotlinx.serialization.json.JsonPrimitive(hash) } ?: kotlinx.serialization.json.JsonNull),
                            "frontiers" to kotlinx.serialization.json.JsonArray(value.frontiers.map { ref ->
                                lanSyncJson.encodeToJsonElement(SyncVersionRef.serializer(), ref)
                            })))
                    })
                }
                Files.writeString(root.resolve("phases.jsonl"), kotlinx.serialization.json.JsonObject(fields).toString() + "\n",
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND)
            }
            f.card("a", "原角色"); val first = f.publish(setOf(unit))
            assertEquals(LanSyncGroupNativeApplyStatus.APPLIED, requireNotNull(n.owner().apply(n.plan())).status)
            val baseline = n.owner().state()
            assertEquals(1L, baseline.completedSequence); assertNull(baseline.pendingTransaction)
            assertEquals(setOf(unit), baseline.units.keys)
            assertEquals(setOf(first.reference()), baseline.units.getValue(unit).frontiers)
            val card = f.target.resolve("entities/character_cards/a.json")
            val original = Files.readAllBytes(card)
            Files.write(root.resolve("observed-original-card.json"), original)
            val origin = Files.readAllBytes(n.control.resolve("origin.protected"))
            val firstReceipt = n.control.resolve("receipt-0000000000000000001.protected")
            val firstReceiptBytes = Files.readAllBytes(firstReceipt)
            phase("BASELINE_APPLIED", baseline)

            f.card("a", "收到的新内容"); val next = f.publish(setOf(unit)); val plan = n.plan()
            assertEquals(setOf(unit), plan.advances.keys)
            assertEquals(setOf(next.reference()), plan.advances.getValue(unit).frontiers)
            var injections = 0
            val failure = assertFailsWith<IOException> { n.owner { point ->
                if (point == "NATIVE_DATA_APPLIED") {
                    injections++
                    throw IOException("SYNTHETIC_FRESH_WORKSPACE_CONTROL_RECEIPT_LOSS")
                }
            }.apply(plan) }
            assertEquals("SYNTHETIC_FRESH_WORKSPACE_CONTROL_RECEIPT_LOSS", failure.message)
            assertEquals(1, injections)
            val pending = n.owner().state()
            assertEquals(baseline.completedSequence, pending.completedSequence)
            assertEquals(plan.plan.transaction, pending.pendingTransaction)
            assertEquals(baseline.units, pending.units)
            assertTrue(f.workspace.verifiedApplied(plan.plan.transaction))
            assertEquals("收到的新内容", n.readCard("a").name)
            Files.write(root.resolve("observed-applied-card.json"), Files.readAllBytes(card))
            val secondReceipt = n.control.resolve("receipt-0000000000000000002.protected")
            assertFalse(Files.exists(secondReceipt))
            phase("DATA_APPLIED_CONTROL_RECEIPT_MISSING", pending)

            n.localCard("a", "随后本机合法编辑", updatedAt = 3)
            val later = Files.readAllBytes(card)
            Files.write(root.resolve("observed-later-card.json"), later)
            val laterTime = Files.getLastModifiedTime(Files.setLastModifiedTime(card, FileTime.fromMillis(1_700_000_000_000)))
            val nativeEvents = mutableListOf<String>()
            val journalEvents = mutableListOf<String>()
            fun reopenedWorkspace() = LanSyncWorkspace(f.target, f.state, { Path.of(it) }, observeJournal = { point, _ ->
                journalEvents += point
                check(point != "ENTRY") { "SYNTHETIC_RECOVERY_REPLAYED_A_NATIVE_ENTRY" }
            })
            fun reopenedOwner(workspace: LanSyncWorkspace) = n.owner(workspaceOwner = workspace, observe = { point ->
                nativeEvents += point
                check(point != "NATIVE_DATA_APPLIED") { "SYNTHETIC_RECOVERY_REAPPLIED_NATIVE_DATA" }
            })

            val freshWorkspace = reopenedWorkspace(); assertNotSame(f.workspace, freshWorkspace)
            val freshOwner = reopenedOwner(freshWorkspace)
            assertEquals(pending, freshOwner.state())
            assertTrue(freshWorkspace.verifiedApplied(plan.plan.transaction))
            assertFalse(Files.exists(secondReceipt))
            val recovered = freshOwner.recover()
            assertEquals(2L, recovered.completedSequence); assertNull(recovered.pendingTransaction)
            assertEquals(setOf(unit), recovered.units.keys)
            assertEquals(next.changes.getValue(unit).valueHash, recovered.units.getValue(unit).valueHash)
            assertEquals(setOf(next.reference()), recovered.units.getValue(unit).frontiers)
            assertEquals(1, nativeEvents.count { it == "NATIVE_CONTROL_RECEIPT_RETAINED" })
            assertEquals(1, nativeEvents.count { it == "NATIVE_RECEIPT_RECOVERED" })
            assertContentEquals(later, Files.readAllBytes(card)); assertEquals(laterTime, Files.getLastModifiedTime(card))
            assertContentEquals(origin, Files.readAllBytes(n.control.resolve("origin.protected")))
            assertContentEquals(firstReceiptBytes, Files.readAllBytes(firstReceipt))
            val secondReceiptBytes = Files.readAllBytes(secondReceipt)
            phase("FRESH_WORKSPACE_OWNER_RECOVERED", recovered)

            val preimage = freshWorkspace.recovery.list().single { it.targetBinding == lanSyncHash(
                kotlinx.serialization.json.JsonObject(plan.plan.snapshot.hashes().mapValues { row -> kotlinx.serialization.json.JsonPrimitive(row.value) })) }
            freshWorkspace.recovery.verify(preimage)
            assertEquals("原角色", freshWorkspace.recovery.snapshot(preimage).records.single { it.key == unit }.text("name"))
            var originalFound = false
            freshWorkspace.recovery.originals(preimage) { row, path ->
                if (row.relative == "entities/character_cards/a.json") {
                    assertContentEquals(original, Files.readAllBytes(path)); originalFound = true
                }
            }
            assertTrue(originalFound)

            val againWorkspace = reopenedWorkspace(); assertNotSame(freshWorkspace, againWorkspace)
            val againOwner = reopenedOwner(againWorkspace); assertNotSame(freshOwner, againOwner)
            assertEquals(recovered, againOwner.recover())
            val receipt = requireNotNull(againOwner.apply(plan))
            assertEquals(LanSyncGroupNativeApplyStatus.APPLIED, receipt.status)
            assertEquals(plan.plan.transaction, receipt.transaction); assertEquals(setOf(unit), receipt.advancedUnits)
            assertEquals(recovered, againOwner.recover())
            assertEquals(1, nativeEvents.count { it == "NATIVE_CONTROL_RECEIPT_RETAINED" })
            assertEquals(1, nativeEvents.count { it == "NATIVE_RECEIPT_RECOVERED" })
            assertFalse("NATIVE_DATA_APPLIED" in nativeEvents); assertFalse("ENTRY" in journalEvents)
            assertContentEquals(later, Files.readAllBytes(card)); assertEquals(laterTime, Files.getLastModifiedTime(card))
            assertContentEquals(origin, Files.readAllBytes(n.control.resolve("origin.protected")))
            assertContentEquals(firstReceiptBytes, Files.readAllBytes(firstReceipt))
            assertContentEquals(secondReceiptBytes, Files.readAllBytes(secondReceipt))
            assertEquals(2L, Files.newDirectoryStream(n.control, "receipt-*.protected").use { it.count().toLong() })
            againWorkspace.recovery.verify(preimage)
            Files.write(root.resolve("native-events.txt"), nativeEvents)
            Files.write(root.resolve("journal-events.txt"), journalEvents)
            phase("SECOND_RECONSTRUCTION_AND_HISTORICAL_RETRY_NO_REPLAY", againOwner.state())
            completed = true
        } finally {
            if (retained == null && completed) {
                check(root.startsWith(Path.of(System.getProperty("java.io.tmpdir")).toRealPath()))
                check(root.toFile().deleteRecursively())
            } else println("NATIVE_REOPEN_SYNTHETIC_EVIDENCE_ROOT=$root")
        }
    }

    @Test fun anIntentWithoutAuthorizedNativeWritesIsRetainedAsNotAppliedAndRequiresAFreshPlan() = withNode { n ->
        val a = "character_cards/a"; val f = n.f
        f.card("a", "收到的新内容"); f.publish(setOf(a)); val plan = n.plan()
        assertFailsWith<IOException> { n.owner { if (it == "NATIVE_INTENT_RETAINED") throw IOException("SYNTHETIC_BEFORE_NATIVE_WAL") }.apply(plan) }
        assertFalse(f.workspace.applied(plan.plan.transaction))
        assertTrue(n.owner().recover().units.isEmpty())
        val old = requireNotNull(n.owner().apply(plan)); assertEquals(LanSyncGroupNativeApplyStatus.NOT_APPLIED, old.status)
        assertTrue(old.advancedUnits.isEmpty())
        val fresh = n.plan(); assertNotEquals(plan.plan.transaction, fresh.plan.transaction)
        assertEquals(LanSyncGroupNativeApplyStatus.APPLIED, requireNotNull(n.owner().apply(fresh)).status)
        assertEquals("收到的新内容", n.readCard("a").name)
    }

    @Test fun retainedMembershipForkAllowsOnlyVerifiedAppliedReceiptRepairWithoutReplayingNativeData() = withNode { n ->
        val unit = "character_cards/a"; val f = n.f
        f.card("a", "原角色"); f.publish(setOf(unit)); n.owner().apply(n.plan())
        f.card("a", "已收新角色"); val version = f.publish(setOf(unit)); val plan = n.plan()
        assertFailsWith<IOException> { n.owner { point ->
            if (point == "NATIVE_DATA_APPLIED") throw IOException("SYNTHETIC_COMMITTED_BEFORE_CONTROL_RECEIPT")
        }.apply(plan) }
        assertTrue(f.workspace.verifiedApplied(plan.plan.transaction))
        assertEquals(plan.plan.transaction, n.owner().state().pendingTransaction)
        n.localCard("a", "已应用后本机再次编辑")
        val parent = f.custody().ledger().current()
        val left = f.source.sign(parent.copy(id = SyncStoreId.random(), parent = parent.reference(), sequence = parent.sequence + 1))
        val right = f.source.sign(left.copy(id = SyncStoreId.random()))
        assertFailsWith<IllegalArgumentException> { f.custody().update(listOf(left, right)) }
        assertEquals(setOf(left.reference(), right.reference()), f.custody().recoveryGraph().admittedTips())
        val marker = n.control.resolve("receipt-0000000000000000002.protected")
        assertFalse(Files.exists(marker))

        assertEquals(setOf(version.reference()), n.owner().recoveryFrontiers().first)
        val originalReceipt = Files.readAllBytes(marker)
        assertEquals(setOf(version.reference()), n.owner().recoveryFrontiers().first)
        assertContentEquals(originalReceipt, Files.readAllBytes(marker))
        assertEquals("已应用后本机再次编辑", n.readCard("a").name)
        assertEquals(setOf(left.reference(), right.reference()), f.custody().recoveryGraph().admittedTips())
        assertNull(n.owner().state().pendingTransaction)
    }

    @Test fun signedForkFinishesOnlyThePreviouslyAuthorizedNativeTransactionAndPreservesLaterEdits() {
        for (point in listOf("AUTHORIZED", "ENTRY")) {
            verifyInterruptedAuthorizedApply(point, foreignEdit = false)
        }
        verifyInterruptedAuthorizedApply("ENTRY", foreignEdit = true)
    }

    private fun verifyInterruptedAuthorizedApply(stopAt: String, foreignEdit: Boolean) {
        var stop = false
        withNode(observeJournal = { point, index ->
            if (stop && point == stopAt && (index == -1 || index == 0)) throw IOException("SYNTHETIC_AUTHORIZED_APPLY_INTERRUPTED")
        }) { n ->
            val f = n.f
            val units = setOf("character_cards/a", "character_cards/b")
            f.card("a", "原角色甲"); f.card("b", "原角色乙")
            f.publish(units)
            assertNotNull(n.owner().apply(n.plan()))
            f.card("a", "已批准更改甲"); f.card("b", "已批准更改乙")
            val version = f.publish(units)
            val plan = n.plan()
            assertEquals(units, plan.advances.keys)
            stop = true
            try {
                assertEquals("SYNTHETIC_AUTHORIZED_APPLY_INTERRUPTED", assertFailsWith<IOException> {
                    n.owner().apply(plan)
                }.message)
            } finally { stop = false }
            val transaction = plan.plan.transaction
            assertTrue(f.workspace.authorized(transaction))
            assertFalse(f.workspace.verifiedApplied(transaction))
            assertEquals(transaction, n.owner().state().pendingTransaction)
            val changed = listOf("a", "b").filter { n.readCard(it).name.startsWith("已批准更改") }
            assertEquals(if (stopAt == "ENTRY") 1 else 0, changed.size)

            val parent = f.custody().ledger().current()
            val left = f.source.sign(parent.copy(id = SyncStoreId.random(), parent = parent.reference(), sequence = parent.sequence + 1))
            val right = f.source.sign(left.copy(id = SyncStoreId.random()))
            val heads = setOf(left.reference(), right.reference())
            assertFailsWith<IllegalArgumentException> { f.custody().update(listOf(left, right)) }
            assertEquals(heads, f.custody().recoveryGraph().admittedTips())
            val marker = n.control.resolve("receipt-0000000000000000002.protected")
            assertFalse(Files.exists(marker))

            val draft = Files.createDirectories(f.target.resolve("entities/chat_drafts")).resolve("local-draft.json")
            LanSyncJsonFiles.write(draft, ChatDraft.serializer(), ChatDraft("local-draft", "合成未发草稿", updatedAt = 1))
            val text = Files.readAllBytes(draft)
            val alreadyWritten = changed.singleOrNull()?.let { f.target.resolve("entities/character_cards/$it.json") }
            val retainedTime = alreadyWritten?.let {
                Files.setLastModifiedTime(it, FileTime.fromMillis(1_700_000_000_000))
                Files.getLastModifiedTime(it)
            }
            val later = listOf("a", "b").first { it !in changed }
            if (foreignEdit) {
                n.localCard(later, "中断之后再次编辑")
                assertEquals("SYNC_FOREIGN_CHANGE_RECOVERY_REFUSED", assertFailsWith<IllegalArgumentException> {
                    n.owner().recoveryFrontiers()
                }.message)
                assertEquals("中断之后再次编辑", n.readCard(later).name)
                assertFalse(f.workspace.verifiedApplied(transaction))
                assertFalse(Files.exists(marker))
            } else {
                assertEquals(setOf(version.reference()), n.owner().recoveryFrontiers().first)
                assertTrue(f.workspace.verifiedApplied(transaction))
                assertEquals("已批准更改甲", n.readCard("a").name)
                assertEquals("已批准更改乙", n.readCard("b").name)
                val receipt = Files.readAllBytes(marker)
                assertEquals(setOf(version.reference()), n.owner().recoveryFrontiers().first)
                assertContentEquals(receipt, Files.readAllBytes(marker))
                assertNull(n.owner().state().pendingTransaction)
            }
            alreadyWritten?.let { assertEquals(retainedTime, Files.getLastModifiedTime(it)) }
            assertContentEquals(text, Files.readAllBytes(draft))
            assertEquals(heads, f.custody().recoveryGraph().admittedTips())
        }
    }

    @Test fun rawOnlySourceChangesAndLiveLedgerRotationRefuseAStaleFrozenPlan() = withNode { n ->
        val a = "character_cards/a"; val f = n.f
        f.card("a", "原角色"); f.publish(setOf(a)); n.owner().apply(n.plan())
        f.card("a", "收到的新内容"); f.publish(setOf(a)); val stale = n.plan()
        n.localCard("a", "原角色", updatedAt = 2)
        assertEquals("SYNC_GROUP_NATIVE_SOURCE_CHANGED", assertFailsWith<IllegalArgumentException> { n.owner().apply(stale) }.message)
        assertEquals(1L, n.owner().state().completedSequence)
        val fresh = n.plan()
        val key = SyncStreamingCipher.create(f.source.cipher.group)
        val row = f.source.sign(f.source.genesis.copy(id = SyncStoreId.random(), parent = f.source.genesis.reference(), sequence = 2,
            epoch = key.epoch, keyCommitment = key.keyCommitment()))
        f.custody().update(listOf(row))
        assertEquals("SYNC_GROUP_NATIVE_VIEW_CHANGED", assertFailsWith<IllegalArgumentException> { n.owner().apply(fresh) }.message)
        assertEquals("原角色", n.readCard("a").name)
    }

    @Test fun missingOriginsOrAcknowledgedHistoryNeverCreateAnEmptyReplacementState() = withNode { n ->
        val a = "character_cards/a"; val f = n.f
        f.card("a", "原角色"); f.publish(setOf(a)); n.owner().apply(n.plan())
        Files.delete(n.control.resolve("receipt-0000000000000000001.protected"))
        assertEquals("SYNC_GROUP_NATIVE_HISTORY_MISSING", assertFailsWith<IllegalArgumentException> { n.owner().state() }.message)
        Files.delete(n.control.resolve("origin.protected"))
        assertEquals("SYNC_GROUP_NATIVE_ORIGIN_MISSING", assertFailsWith<IllegalArgumentException> { n.owner().state() }.message)
        assertEquals("原角色", n.readCard("a").name)
    }

    @Test fun anAuthorizedWorkspaceInterruptionRecoversBeforeNativeControlAdvances() {
        val root = Files.createTempDirectory("synthetic-native-group-wal-").toRealPath(); var interrupt = false
        try {
            val n = Node(root) { stage, _ -> if (interrupt && stage == "AUTHORIZED") { interrupt = false; throw IOException("SYNTHETIC_AFTER_WAL_AUTHORIZATION") } }
            val a = "character_cards/a"; val f = n.f
            f.card("a", "原角色"); f.publish(setOf(a)); n.owner().apply(n.plan())
            f.card("a", "收到的新内容"); val next = f.publish(setOf(a)); val plan = n.plan(); interrupt = true
            assertFailsWith<IOException> { n.owner().apply(plan) }
            assertFalse(f.workspace.applied(plan.plan.transaction)); assertEquals("原角色", n.readCard("a").name)
            assertEquals(setOf(next.reference()), n.owner().recover().units.getValue(a).frontiers)
            assertEquals("收到的新内容", n.readCard("a").name)
            assertTrue(f.workspace.applied(plan.plan.transaction))
        } finally { check(root.toFile().deleteRecursively()) }
    }
}
