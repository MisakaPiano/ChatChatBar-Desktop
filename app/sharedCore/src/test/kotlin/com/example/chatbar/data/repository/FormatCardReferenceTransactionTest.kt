package com.example.chatbar.data.repository

import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.ChatSession
import com.example.chatbar.data.local.entity.FormatCard
import com.example.chatbar.data.operation.AppDataOperationGate
import com.example.chatbar.domain.lanSync.LanSyncOperationGate
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.*

class FormatCardReferenceTransactionTest {
    private fun fixture(work: suspend (Path) -> Unit): Unit = runBlocking {
        val root = Files.createTempDirectory("synthetic-format-reference-").toRealPath()
        try { withTimeout(10_000) { work(root) } }
        finally { check(root.toFile().deleteRecursively()) }
    }

    private fun session(id: String = "chat") = ChatSession(id, "character", "合成会话", createdAt = 1, updatedAt = 1)
    private fun card(id: String = "format") = FormatCard(id, "合成格式", "", createdAt = 1)
    private fun sessionBytes(root: Path) = Files.readAllBytes(root.resolve("entities/chat_sessions/chat.json"))

    @Test fun deletedSelectionRejectsLateSettingsDirectUpdateAndNewSessionWithoutWriting(): Unit = fixture { root ->
        val storage = JsonFileStorage(root)
        val formats = FormatCardRepository(storage)
        val chats = ChatRepository(JsonFileStorage(root))
        formats.save(card())
        val baseline = chats.createSession(session())
        val draft = baseline.copy(formatCardId = "format", supplementarySetting = "尚未保存的输入")
        val before = sessionBytes(root)
        formats.delete("format")
        assertFailsWith<ChatRepository.FormatCardUnavailableException> { chats.saveSessionSettingsDraft(baseline, draft) }
        assertFailsWith<ChatRepository.FormatCardUnavailableException> { chats.updateSession(draft) }
        assertFailsWith<ChatRepository.FormatCardUnavailableException> { chats.createSession(draft.copy(id = "new")) }
        assertContentEquals(before, sessionBytes(root))
        assertNull(chats.getSession("new"))
        assertEquals("尚未保存的输入", draft.supplementarySetting)
        formats.save(card("replacement"))
        assertEquals("replacement", chats.saveSessionSettingsDraft(baseline, draft.copy(formatCardId = "replacement")).formatCardId)
    }

    @Test fun savedReferencePreventsLaterDeletionAcrossStorageInstances(): Unit = fixture { root ->
        val formats = FormatCardRepository(JsonFileStorage(root), JsonFileStorage(root.toFile().canonicalFile.toPath()))
        val chats = ChatRepository(JsonFileStorage(root))
        formats.save(card())
        val baseline = chats.createSession(session())
        chats.saveSessionSettingsDraft(baseline, baseline.copy(formatCardId = "format"))
        assertFailsWith<FormatCardRepository.InUseException> { formats.delete("format") }
        assertNotNull(formats.getById("format"))
        chats.saveSessionSettingsDraft(requireNotNull(chats.getSession("chat")), baseline)
        formats.delete("format")
        assertNull(formats.getById("format"))
    }

    /** Pause at deleteEntity's normal admission: the preceding strict session scan has returned.
     * This uses existing storage/gate boundaries, not a production deletion hook or timed sleep. */
    @Test fun aSettingsSaveArrivingAfterTheDeleteScanCannotReintroduceTheDeletedId(): Unit = fixture { root ->
        val gate = BoundaryGate("delete", 3)
        val storage = JsonFileStorage(root, gate)
        val formats = FormatCardRepository(storage, JsonFileStorage(root.toFile().canonicalFile.toPath(), gate))
        val alias = Files.createDirectory(root.resolve("alias-hop")).resolve("..")
        val competingStorage = JsonFileStorage(alias, gate)
        val contended = CompletableDeferred<Unit>()
        competingStorage.onFormatReferenceContention = { contended.complete(Unit) }
        val chats = ChatRepository(competingStorage)
        formats.save(card())
        val baseline = chats.createSession(session())
        val before = sessionBytes(root)
        coroutineScope {
            val deleting = async(CoroutineName("delete")) { formats.delete("format") }
            gate.paused.await()
            val saving = async(CoroutineName("save"), start = CoroutineStart.UNDISPATCHED) {
                runCatching { chats.saveSessionSettingsDraft(baseline, baseline.copy(formatCardId = "format")) }
            }
            contended.await() // Actual tryLock failed, not merely outer normal admission.
            assertFalse(saving.isCompleted)
            gate.release.complete(Unit)
            deleting.await()
            assertIs<ChatRepository.FormatCardUnavailableException>(saving.await().exceptionOrNull())
        }
        assertNull(formats.getById("format"))
        assertContentEquals(before, sessionBytes(root))
    }

    @Test fun deletionWaitsForAValidatedReferenceCommitThenRefusesTheInUseCard(): Unit = fixture { root ->
        // Root transaction, latest session read, current session read, strict card read,
        // then saveEntity admission. Pause before the atomic session commit.
        val gate = BoundaryGate("save", 5)
        val competingStorage = JsonFileStorage(root, gate)
        val contended = CompletableDeferred<Unit>()
        competingStorage.onFormatReferenceContention = { contended.complete(Unit) }
        val formats = FormatCardRepository(competingStorage, JsonFileStorage(root, gate))
        val chats = ChatRepository(JsonFileStorage(root, gate))
        formats.save(card())
        val baseline = chats.createSession(session())
        coroutineScope {
            val saving = async(CoroutineName("save")) {
                chats.saveSessionSettingsDraft(baseline, baseline.copy(formatCardId = "format"))
            }
            gate.paused.await()
            assertNull(chats.getSession("chat")?.formatCardId)
            val deleting = async(CoroutineName("delete"), start = CoroutineStart.UNDISPATCHED) {
                runCatching { formats.delete("format") }
            }
            contended.await()
            assertFalse(deleting.isCompleted)
            gate.release.complete(Unit)
            assertEquals("format", saving.await().formatCardId)
            assertIs<FormatCardRepository.InUseException>(deleting.await().exceptionOrNull())
        }
        assertNotNull(formats.getById("format"))
        assertEquals("format", chats.getSession("chat")?.formatCardId)
    }

    @Test fun anExistingDanglingBindingIsPreservedUntilAnExplicitValidChange(): Unit = fixture { root ->
        val storage = JsonFileStorage(root)
        val chats = ChatRepository(storage)
        val old = session().copy(formatCardId = "old-missing")
        // A legacy library is input, not permission for ordinary createSession to add bad references.
        storage.saveEntity("chat_sessions", old.id, old, ChatSession.serializer())
        val before = sessionBytes(root)
        assertFailsWith<ChatRepository.FormatCardUnavailableException> {
            chats.saveSessionSettingsDraft(old, old.copy(formatCardId = "another-missing"))
        }
        assertContentEquals(before, sessionBytes(root))
        assertEquals("old-missing", chats.saveSessionSettingsDraft(old, old.copy(isPinned = true)).formatCardId)
        val latest = requireNotNull(chats.getSession(old.id))
        assertNull(chats.saveSessionSettingsDraft(latest, latest.copy(formatCardId = null)).formatCardId)
    }

    @Test fun corruptSelectedCardDoesNotOverwriteTheSession(): Unit = fixture { root ->
        val chats = ChatRepository(JsonFileStorage(root))
        val baseline = chats.createSession(session())
        val before = sessionBytes(root)
        Files.writeString(Files.createDirectories(root.resolve("entities/format_cards")).resolve("broken.json"), "{")
        assertFailsWith<ChatRepository.FormatCardUnavailableException> {
            chats.saveSessionSettingsDraft(baseline, baseline.copy(formatCardId = "broken"))
        }
        assertContentEquals(before, sessionBytes(root))
    }

    @Test fun wrongInternalIdentityAndRealReadFailureCannotBecomeNewReferences(): Unit = fixture { root ->
        val storage = JsonFileStorage(root)
        val chats = ChatRepository(storage)
        val baseline = chats.createSession(session())
        val before = sessionBytes(root)
        storage.saveEntity("format_cards", "selected", card("different"), FormatCard.serializer())
        assertFailsWith<ChatRepository.FormatCardUnavailableException> {
            chats.saveSessionSettingsDraft(baseline, baseline.copy(formatCardId = "selected"))
        }
        // A directory at the exact JSON filename produces actual filesystem ReadError on both platforms.
        Files.createDirectory(root.resolve("entities/format_cards/unreadable.json"))
        assertIs<JsonFileStorage.EntityReadResult.ReadError>(storage.readEntityStrict("format_cards", "unreadable", FormatCard.serializer()))
        val failure = assertFailsWith<ChatRepository.FormatCardUnavailableException> {
            chats.saveSessionSettingsDraft(baseline, baseline.copy(formatCardId = "unreadable"))
        }
        assertIs<java.io.IOException>(failure.cause)
        assertContentEquals(before, sessionBytes(root))
    }

    @Test fun transferRollbackRetainsACardAlreadySelectedByAnOrdinarySession(): Unit = fixture { root ->
        val formats = FormatCardRepository(JsonFileStorage(root), JsonFileStorage(root))
        val chats = ChatRepository(JsonFileStorage(root))
        formats.save(card())
        chats.createSession(session().copy(formatCardId = "format"))
        val before = sessionBytes(root)
        assertFailsWith<FormatCardRepository.InUseException> { formats.deleteForTransferRollback("format") }
        assertNotNull(formats.getById("format"))
        assertContentEquals(before, sessionBytes(root))
    }

    @Test fun crossInstanceUnrelatedDraftReadsLatestOnlyAfterEnteringTheRootTransaction(): Unit = fixture { root ->
        val storage = JsonFileStorage(root)
        val formats = FormatCardRepository(storage)
        formats.save(card()); formats.save(card("new"))
        val baseline = ChatRepository(storage).createSession(session().copy(formatCardId = "format"))
        val firstStorage = JsonFileStorage(root)
        val secondStorage = JsonFileStorage(root)
        val firstWait = CompletableDeferred<Unit>(); val secondWait = CompletableDeferred<Unit>()
        firstStorage.onFormatReferenceContention = { firstWait.complete(Unit) }
        secondStorage.onFormatReferenceContention = { secondWait.complete(Unit) }
        val held = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        coroutineScope {
            val owner = async { storage.withFormatCardReferences { held.complete(Unit); release.await() } }
            held.await()
            val switch = async { ChatRepository(firstStorage).saveSessionSettingsDraft(baseline, baseline.copy(formatCardId = "new")) }
            firstWait.await()
            val unrelated = async { ChatRepository(secondStorage).saveSessionSettingsDraft(baseline, baseline.copy(isPinned = true)) }
            secondWait.await()
            release.complete(Unit)
            owner.await(); switch.await()
            val merged = unrelated.await()
            assertTrue(merged.isPinned)
            assertEquals("new", merged.formatCardId)
        }
    }

    @Test fun cancellingARootWaiterLetsMaintenanceDrainWithoutAQueuedWrite(): Unit = fixture { root ->
        val gate = LanSyncOperationGate()
        val storage = JsonFileStorage(root, gate)
        val waiterStorage = JsonFileStorage(root, gate)
        val contended = CompletableDeferred<Unit>()
        waiterStorage.onFormatReferenceContention = { contended.complete(Unit) }
        val held = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val maintenanceEntered = CompletableDeferred<Unit>(); val finishMaintenance = CompletableDeferred<Unit>()
        coroutineScope {
            val owner = async { storage.withFormatCardReferences { held.complete(Unit); release.await() } }
            held.await()
            val waiting = async { ChatRepository(waiterStorage).createSession(session()) }
            contended.await()
            val maintenance = async(start = CoroutineStart.UNDISPATCHED) {
                gate.exclusive { maintenanceEntered.complete(Unit); finishMaintenance.await() }
            }
            assertFalse(maintenanceEntered.isCompleted)
            waiting.cancelAndJoin()
            release.complete(Unit)
            owner.await()
            maintenanceEntered.await()
            val lateNormal = async(start = CoroutineStart.UNDISPATCHED) { storage.withNormalOperation { Unit } }
            assertFalse(lateNormal.isCompleted)
            finishMaintenance.complete(Unit)
            maintenance.await(); lateNormal.await()
        }
        assertNull(ChatRepository(storage).getSession("chat"))
    }

    private class BoundaryGate(private val pausedOperation: String, private val pauseAt: Int) : AppDataOperationGate {
        private val admission = LanSyncOperationGate()
        private val calls = AtomicInteger()
        val paused = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        override suspend fun <T> withNormalOperation(operation: suspend () -> T): T {
            val name = currentCoroutineContext()[CoroutineName]?.name
            if (name == pausedOperation) {
                if (calls.incrementAndGet() == pauseAt) {
                    paused.complete(Unit)
                    release.await()
                }
            }
            return admission.withNormalOperation(operation)
        }
    }
}
