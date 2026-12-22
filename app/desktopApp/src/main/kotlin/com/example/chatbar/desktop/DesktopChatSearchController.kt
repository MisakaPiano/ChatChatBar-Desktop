package com.example.chatbar.desktop

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal data class DesktopChatSearchNavigation(
    val hit: DesktopChatBodyHit?,
    val query: String,
    val isCurrent: () -> Boolean,
    val publishIfCurrent: (() -> Boolean) -> Boolean,
    val targetSessionId: String = requireNotNull(hit).sessionId,
    val validateSessionText: (suspend () -> Boolean)? = null,
)

internal data class DesktopChatSearchState(
    val open: Boolean = false,
    val currentSessionId: String? = null,
    val allSessions: Boolean = false,
    val query: String = "",
    val searching: Boolean = false,
    val navigating: Boolean = false,
    val result: DesktopChatBodySearchResult? = null,
    val error: String? = null,
)

/** Search lifetime is independent of generation, the composer and the original title filter. */
internal class DesktopChatSearchController(private val reader: DesktopChatBodySearch) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableState = MutableStateFlow(DesktopChatSearchState())
    val state = mutableState.asStateFlow()
    private var job: Job? = null
    private var revision = 0L
    private val lock = Any()

    fun open(sessionId: String?, allSessions: Boolean = sessionId == null) = synchronized(lock) {
        revision++; job?.cancel()
        mutableState.value = DesktopChatSearchState(open = true, currentSessionId = sessionId, allSessions = allSessions)
    }
    fun close() = synchronized(lock) {
        revision++; job?.cancel(); job = null
        mutableState.update { it.copy(open = false, searching = false, navigating = false) }
    }
    fun editQuery(query: String) = synchronized(lock) {
        revision++; job?.cancel()
        mutableState.update { it.copy(query = query, searching = false, navigating = false, result = null, error = null) }
    }
    fun useAllSessions(all: Boolean) = synchronized(lock) {
        revision++; job?.cancel()
        mutableState.update { it.copy(allSessions = all, searching = false, navigating = false, result = null, error = null) }
    }
    fun submit() = synchronized(lock) {
        job?.cancel()
        val snapshot = state.value
        if (!snapshot.open) return@synchronized
        val token = ++revision
        mutableState.update { it.copy(searching = true, navigating = false, error = null, result = null) }
        job = scope.launch {
            try {
                val result = reader.search(snapshot.query, if (snapshot.allSessions) null else snapshot.currentSessionId)
                synchronized(lock) { if (token == revision) mutableState.update { it.copy(searching = false, result = result) } }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                synchronized(lock) { if (token == revision) mutableState.update {
                    it.copy(searching = false, error = if (snapshot.query.isBlank()) "请输入正文关键字" else "正文搜索未完成，请重试")
                } }
            }
        }
    }
    fun navigate(hit: DesktopChatBodyHit, open: suspend (DesktopChatSearchNavigation) -> Boolean) = synchronized(lock) {
        val snapshot = state.value
        if (!snapshot.open || snapshot.navigating || snapshot.result?.hits?.contains(hit) != true) return@synchronized
        val token = ++revision
        job?.cancel()
        mutableState.update { it.copy(navigating = true, error = null) }
        job = scope.launch {
            try {
                val valid = reader.stillMatches(hit, requireNotNull(snapshot.result).query)
                ensureActive()
                val request = DesktopChatSearchNavigation(hit, requireNotNull(snapshot.result).query,
                    isCurrent = { synchronized(lock) { token == revision && state.value.open } },
                    publishIfCurrent = { publish -> synchronized(lock) {
                        if (token == revision && state.value.open) publish() else false
                    } })
                val found = valid && open(request)
                val unchanged = found || (valid && reader.stillMatches(hit, requireNotNull(snapshot.result).query))
                synchronized(lock) { if (token == revision) mutableState.update {
                    if (found) it.copy(open = false, navigating = false)
                    else it.copy(navigating = false, error = if (!unchanged) "结果已变化，请重新搜索" else "暂未定位消息；请先处理未保存的设置或记忆，再点击结果")
                } }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                synchronized(lock) { if (token == revision) mutableState.update { it.copy(navigating = false, error = "消息暂时无法读取，请重新搜索") } }
            }
        }
    }
    suspend fun closeAndDrain() {
        val pending = synchronized(lock) { revision++; job?.cancel(); job }
        pending?.join(); scope.cancel()
    }
}
