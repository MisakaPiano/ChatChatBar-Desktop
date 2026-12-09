package com.example.chatbar.validation

import android.content.ContextWrapper
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.ChatMessage
import com.example.chatbar.data.local.entity.MessageRole
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SelectionAtomicityReviewTest {
    @get:Rule val temp = TemporaryFolder()
    @Serializable private data class Owner(val sessionId: String)
    private fun storage(root: File) = JsonFileStorage(object : ContextWrapper(null) { override fun getFilesDir() = root })
    @Test fun writerCannotChangeOwnershipBetweenSelectionAndBodyDecode() = runTest {
        val root = temp.newFolder(); val store = storage(root)
        val old = ChatMessage("extra_m", "chat", MessageRole.USER, "old body", createdAt = 1, updatedAt = 1)
        val replacement = old.copy(id = "m", sessionId = "chat_extra", content = "new foreign body")
        // Both are valid composite storage keys under the existing opaque-ID protocol.
        assertEquals("${old.sessionId}_${old.id}", "${replacement.sessionId}_${replacement.id}")
        store.saveEntity("chat_messages", "chat_extra_m", old, ChatMessage.serializer())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val attempted = AtomicBoolean(false)
        var writer: Deferred<Unit>? = null
        try {
            val selected = withContext(Dispatchers.IO) {
                store.loadEntityIfSelected("chat_messages", "chat_extra_m", ChatMessage.serializer(), Owner.serializer()) { header ->
                    assertEquals("chat", header.sessionId)
                    writer = scope.async(start = CoroutineStart.UNDISPATCHED) {
                        attempted.set(true)
                        store.saveEntity("chat_messages", "chat_extra_m", replacement, ChatMessage.serializer())
                    }
                    assertTrue(attempted.get())
                    assertFalse("The app writer must suspend until the selected read releases the record lock", writer!!.isCompleted)
                    true
                }
            }
            assertEquals(old, selected)
            withContext(Dispatchers.IO) { withTimeout(5_000) { writer!!.await() } }
            assertEquals(replacement, store.loadEntity("chat_messages", "chat_extra_m", ChatMessage.serializer(), requireReadable = true))
        } finally { scope.cancel() }
    }
    @Test fun selectionCancellationIsPropagatedWithoutChangingTheFile() = runTest {
        val root = temp.newFolder(); val store = storage(root)
        val value = ChatMessage("m", "s", MessageRole.USER, "untouched", createdAt = 1, updatedAt = 1)
        store.saveEntity("chat_messages", "s_m", value, ChatMessage.serializer())
        val file = File(root, "entities/chat_messages/s_m.json"); val before = file.readBytes()
        try {
            store.loadEntityIfSelected("chat_messages", "s_m", ChatMessage.serializer(), Owner.serializer()) {
                throw CancellationException("synthetic cancellation")
            }
            fail("Cancellation must not become a null selection or an IOException")
        } catch (_: CancellationException) {}
        assertArrayEquals(before, file.readBytes())
    }
}
