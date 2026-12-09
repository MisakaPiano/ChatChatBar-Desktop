package com.example.chatbar.ui.home

import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.CharacterCard
import com.example.chatbar.data.local.entity.FormatCard
import com.example.chatbar.data.operation.AppDataOperationGate
import com.example.chatbar.data.repository.CharacterRepository
import com.example.chatbar.data.repository.ChatRepository
import com.example.chatbar.data.repository.FormatCardRepository
import com.example.chatbar.domain.chat.CharacterSessionService
import com.example.chatbar.domain.lanSync.LanSyncOperationGate
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class HomeSessionCreationTest {
    @Test fun deletionAfterTheServiceDefaultLookupKeepsHomeSelectionAndAllowsExplicitRetry(): Unit = runBlocking {
        val root = Files.createTempDirectory("synthetic-home-format-race-").toRealPath()
        try { withTimeout(10_000) {
            val checkedDefault = CompletableDeferred<Unit>(); val continueCreate = CompletableDeferred<Unit>()
            val calls = AtomicInteger()
            val normal = LanSyncOperationGate()
            val gate = object : AppDataOperationGate {
                override suspend fun <T> withNormalOperation(operation: suspend () -> T): T {
                    // Character lookup, default-format lookup, then createSession's root admission.
                    if (currentCoroutineContext()[CoroutineName]?.name == "create" && calls.incrementAndGet() == 3) {
                        checkedDefault.complete(Unit)
                        continueCreate.await()
                    }
                    return normal.withNormalOperation(operation)
                }
            }
            val storage = JsonFileStorage(root, gate)
            val chats = ChatRepository(storage)
            val characters = CharacterRepository(storage)
            val formats = FormatCardRepository(storage)
            formats.save(FormatCard("format", "合成格式", "", createdAt = 1))
            val role = CharacterCard.create("合成角色", greeting = "开场").copy(defaultFormatCardId = "format")
            characters.save(role)
            val service = CharacterSessionService(characters, chats, formats)
            val home = HomeSessionCreation(service::createSessionForCharacter)
            val navigation = mutableListOf<String>()
            val creating = async(CoroutineName("create")) { home.create(role.id) { navigation.add(it) } }
            checkedDefault.await()
            assertTrue(home.state.value.busy)
            formats.delete("format")
            continueCreate.complete(Unit)
            creating.await()
            assertFalse(home.state.value.busy)
            assertEquals(role.id, home.state.value.characterId)
            assertNotNull(home.state.value.error)
            assertTrue(navigation.isEmpty())
            assertTrue(chats.getAllSessions().isEmpty())
            // The retained choice can retry after the user explicitly fixes the role's binding.
            formats.save(FormatCard("replacement", "合成新格式", "", createdAt = 1))
            characters.save(role.copy(defaultFormatCardId = "replacement"))
            home.create(role.id) { navigation.add(it) }
            assertEquals(1, navigation.size)
            assertEquals("replacement", chats.getSession(navigation.single())?.formatCardId)
            assertNull(home.state.value.error)
        } } finally { check(root.toFile().deleteRecursively()) }
    }

    @Test fun cancellationIsRethrownWithoutAFailureNoticeOrSuccessCallback(): Unit = runBlocking {
        val entered = CompletableDeferred<Unit>(); val never = CompletableDeferred<String>()
        val home = HomeSessionCreation { entered.complete(Unit); never.await() }
        var navigated = false
        val creating = async(start = CoroutineStart.UNDISPATCHED) { home.create("role") { navigated = true } }
        entered.await()
        creating.cancel()
        try { creating.await(); fail("Cancellation must propagate") }
        catch (_: CancellationException) { }
        assertFalse(navigated)
        assertFalse(home.state.value.busy)
        assertNull(home.state.value.error)
    }

    @Test fun dismissingTheSelectionIgnoresAnAlreadyCommittedLateReturn(): Unit = runBlocking {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val home = HomeSessionCreation {
            entered.complete(Unit)
            withContext(NonCancellable) { release.await() }
            "committed-session"
        }
        var navigated = false
        val creating = async(start = CoroutineStart.UNDISPATCHED) { home.create("role") { navigated = true } }
        entered.await()
        home.dismiss()
        release.complete(Unit)
        creating.await()
        assertFalse(navigated)
        assertEquals(HomeSessionCreationState(), home.state.value)
    }
}
