package com.example.chatbar.ui.home

import com.example.chatbar.data.repository.ChatRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class HomeSessionCreationState(
    val busy: Boolean = false,
    val characterId: String? = null,
    val error: String? = null,
)

/** The home page owns failure/selection state; failed creation never invokes navigation. */
internal class HomeSessionCreation(private val createSession: suspend (String) -> String) {
    private val mutableState = MutableStateFlow(HomeSessionCreationState())
    val state = mutableState.asStateFlow()
    private var generation = 0L

    fun dismiss() {
        generation++
        mutableState.value = HomeSessionCreationState()
    }

    suspend fun create(characterId: String, onCreated: (String) -> Unit) {
        if (state.value.busy) return
        val operation = ++generation
        mutableState.value = HomeSessionCreationState(busy = true, characterId = characterId)
        val id = try {
            createSession(characterId)
        } catch (cancelled: CancellationException) {
            if (generation == operation) mutableState.value = HomeSessionCreationState(characterId = characterId)
            throw cancelled
        } catch (failure: Exception) {
            if (generation == operation) mutableState.value = HomeSessionCreationState(characterId = characterId,
                error = if (failure is ChatRepository.FormatCardUnavailableException)
                    "角色的格式卡已不可用。请在角色卡设置中重新选择格式卡，再点该角色重试；也可选择其他角色。"
                else "新建对话未确认完成：${failure.message ?: failure::class.simpleName}。请先检查首页会话列表，再决定是否重新创建。")
            return
        }
        if (generation != operation) return
        mutableState.value = HomeSessionCreationState(characterId = characterId)
        onCreated(id)
    }
}
