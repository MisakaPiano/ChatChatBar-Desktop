package com.example.chatbar.desktop

import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.MessageRole
import com.example.chatbar.data.local.entity.ChatMessage
import com.example.chatbar.data.repository.ChatRepository
import java.security.MessageDigest
import java.util.PriorityQueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class DesktopChatBodyHit(
    val sessionId: String,
    val messageId: String,
    val sessionTitle: String,
    val role: MessageRole,
    val excerpt: String,
    val bodyFingerprint: String,
    val createdAt: Long,
    val orderKey: Long,
)

internal data class DesktopChatBodySearchResult(
    val query: String,
    val hits: List<DesktopChatBodyHit>,
    val totalMatches: Long,
    val failedSessionTitles: List<String>,
)

/** Saved current bodies only. Uses strict read-only projections, never an index repair or archive restore. */
internal class DesktopChatBodySearch(private val chats: ChatRepository) {
    companion object {
        const val DISPLAY_LIMIT = 200
        fun matches(message: ChatMessage, hit: DesktopChatBodyHit, query: String): Boolean =
            message.sessionId == hit.sessionId && message.id == hit.messageId && message.role == hit.role &&
                (message.role == MessageRole.USER || message.role == MessageRole.ASSISTANT) &&
                message.displayContent.contains(query, ignoreCase = true) &&
                fingerprint(message.displayContent) == hit.bodyFingerprint
        private fun fingerprint(text: String): String = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    suspend fun search(rawQuery: String, sessionId: String?): DesktopChatBodySearchResult = withContext(Dispatchers.IO) {
        val query = rawQuery.trim()
        require(query.isNotEmpty()) { "请输入正文关键字" }
        val sessions = if (sessionId == null) chats.getSessionsReadOnlyStrict() else {
            val read = chats.readSessionDurable(sessionId)
            require(read is JsonFileStorage.EntityReadResult.Valid && read.value.id == sessionId)
            listOf(read.value)
        }
        val newest = compareBy<DesktopChatBodyHit> { it.createdAt }.thenBy { it.orderKey }
            .thenBy { it.sessionId }.thenBy { it.messageId }
        val retained = PriorityQueue(newest)
        val failures = mutableListOf<String>()
        var total = 0L
        val context = currentCoroutineContext()
        for (session in sessions) {
            context.ensureActive()
            val title = session.displayTitleOverride?.takeIf { it.isNotBlank() } ?: session.title
            // Publish this session's matches only after its complete strict inventory succeeds.
            val local = PriorityQueue(newest)
            var count = 0L
            try {
                chats.visitSavedSearchMessages(session.id) { message ->
                    context.ensureActive()
                    if (message.role == MessageRole.USER || message.role == MessageRole.ASSISTANT) {
                        val body = message.displayContent
                        val index = body.indexOf(query, ignoreCase = true)
                        if (index >= 0) {
                            count++
                            val excerpt = desktopSearchExcerpt(body, index, query.length, before = 50)
                            local.add(DesktopChatBodyHit(session.id, message.id, title, message.role, excerpt,
                                fingerprint(body), message.createdAt, message.orderKey))
                            if (local.size > DISPLAY_LIMIT) local.remove()
                        }
                    }
                    Unit
                }
                total += count
                for (hit in local) {
                    retained.add(hit)
                    if (retained.size > DISPLAY_LIMIT) retained.remove()
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failures.add(title)
            }
        }
        DesktopChatBodySearchResult(query, retained.toList().sortedWith(newest.reversed()), total, failures)
    }

    suspend fun stillMatches(hit: DesktopChatBodyHit, query: String): Boolean = withContext(Dispatchers.IO) {
        var found = false
        chats.visitSavedSearchMessages(hit.sessionId) { message ->
            if (message.id == hit.messageId && message.role == hit.role &&
                (message.role == MessageRole.USER || message.role == MessageRole.ASSISTANT)) {
                found = message.displayContent.contains(query, ignoreCase = true) &&
                    fingerprint(message.displayContent) == hit.bodyFingerprint
            }
            Unit
        }
        found
    }
}

/** Keep complete Unicode characters at both snippet boundaries. */
internal fun desktopSearchExcerpt(text: String, index: Int, length: Int, before: Int): String {
    var start = (index - before).coerceAtLeast(0)
    var end = (index + length + 100).coerceAtMost(text.length)
    if (start > 0 && text[start].isLowSurrogate() && text[start - 1].isHighSurrogate()) start--
    if (end < text.length && end > 0 && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end++
    return (if (start > 0) "…" else "") + text.substring(start, end).replace('\n', ' ').replace('\r', ' ') +
        (if (end < text.length) "…" else "")
}
