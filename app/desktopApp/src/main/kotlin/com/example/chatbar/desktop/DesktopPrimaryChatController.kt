package com.example.chatbar.desktop

import kotlinx.coroutines.withContext

import com.example.chatbar.data.local.entity.ChatMessage
import com.example.chatbar.data.local.entity.ChatSession
import com.example.chatbar.data.local.entity.ChatNarrativeMode
import com.example.chatbar.data.local.entity.ChatScrollPosition
import com.example.chatbar.data.local.entity.ChatMessagePage
import com.example.chatbar.data.local.entity.CharacterCard
import com.example.chatbar.data.local.entity.MessageRole
import com.example.chatbar.data.repository.CharacterRepository
import com.example.chatbar.data.repository.ChatRepository
import com.example.chatbar.data.repository.FormatCardRepository
import com.example.chatbar.data.repository.ModelRepository
import com.example.chatbar.data.repository.SettingsRepository
import com.example.chatbar.data.repository.WorldBookRepository
import com.example.chatbar.data.repository.mergeSettingsDraft
import com.example.chatbar.domain.chat.CharacterSessionService
import com.example.chatbar.domain.card.CharacterGreetingChoice
import com.example.chatbar.domain.card.CharacterGreetingPolicy
import com.example.chatbar.domain.chat.ContextWindowManager
import com.example.chatbar.domain.chat.MessageAlternativeVersionPolicy
import com.example.chatbar.domain.chat.editRoleplayMessageSegment
import com.example.chatbar.domain.chat.parseRoleplayTextSegments
import com.example.chatbar.domain.model.EffectiveModelResolver
import com.example.chatbar.ui.chat.isRetryableGenerationError
import com.example.chatbar.ui.chat.regenerationTargetAssistantMessageId
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicLong
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class DesktopPrimaryChoice(val id: String, val label: String)

/** Explicit UI navigation, separate from continuously captured reading positions. */
internal data class DesktopMessageRevealRequest(
    val position: ChatScrollPosition,
    val requestId: String = UUID.randomUUID().toString(),
    val pending: Boolean = true,
)

internal data class DesktopSessionGreetingSelection(
    val cardId: String,
    val cardName: String,
    val choices: List<CharacterGreetingChoice>,
    val selected: CharacterGreetingChoice,
    val submitting: Boolean = false,
    val requestId: String = UUID.randomUUID().toString(),
    val submissionId: String? = null,
)

internal data class DesktopPrimarySessionItem(
    val id: String,
    val title: String,
    val displayTitleOverride: String?,
    val pinned: Boolean,
    val characterName: String?,
    val lastMessagePreview: String?,
    val avatarReference: String? = null,
) {
    val characterMissing: Boolean get() = characterName == null
}

internal data class DesktopPrimaryChatState(
    val characters: List<DesktopPrimaryChoice> = emptyList(),
    val sessions: List<DesktopPrimarySessionItem> = emptyList(),
    val sessionQuery: String = "",
    val selectedSession: ChatSession? = null,
    val selectedCharacter: CharacterCard? = null,
    val selectedCharacterMissing: Boolean = false,
    val messages: List<ChatMessage> = emptyList(),
    val people: List<DesktopChatPerson> = emptyList(),
    val hasOlderMessages: Boolean = false,
    val hasNewerMessages: Boolean = false,
    val readingPosition: ChatScrollPosition? = null,
    // A same-process return may restore an accepted snapshot whose write is still pending.
    val viewportRestorePosition: ChatScrollPosition? = null,
    val messageRevealRequest: DesktopMessageRevealRequest? = null,
    val readingPositionError: Boolean = false,
    val messageWindowAnchorId: String? = null,
    val messageWindowRevision: Long = 0,
    val totalMessageCount: Int = 0,
    val composerDraft: String = "",
    val pendingImages: List<DesktopPendingImage> = emptyList(),
    val backgroundOpacity: Float = 0.35f,
    val modelUsable: Boolean = false,
    val modelDiagnostic: DesktopModelDiagnostic? = null,
    val configurationMessage: String? = "Select or create a session",
    val sessionSettingsDraft: ChatSession? = null,
    val sessionReplyLengthInput: String = "",
    val sessionSettingsDirty: Boolean = false,
    val sessionSettingsSaving: Boolean = false,
    val sessionSettingsLeavePrompt: Boolean = false,
    val modelChoices: List<DesktopPrimaryChoice> = emptyList(),
    val modelChoicesReadFailed: Boolean = false,
    val modelChoicesObservationRevision: Long = 0,
    val effectiveModels: DesktopEffectiveModelPresentation = DesktopEffectiveModelPresentation(),
    val formatChoices: List<DesktopPrimaryChoice> = emptyList(),
    val worldBookChoices: List<DesktopPrimaryChoice> = emptyList(),
    val globalPlayerName: String? = null,
    val globalPlayerAvatar: String? = null,
    val defaultPlayerAvatar: String? = null,
    val assistantSegmentedBubblesEnabled: Boolean = true,
    val narrativeModesEnabled: Boolean = true,
    val chatBubbleFontScale: Float = 1.0f,
    val alternativeEligibleIds: Set<String> = emptySet(),
    val error: String? = null,
    val status: String? = null,
    val greetingSelection: DesktopSessionGreetingSelection? = null,
    val completedGreetingSessionId: String? = null,
)

internal enum class DesktopRegenerationAction { REGENERATE, RETRY }

internal fun desktopRegenerationAction(
    messages: List<ChatMessage>, selected: ChatMessage, running: DesktopTaskEntry?,
): DesktopRegenerationAction? = when {
    running != null || regenerationTargetAssistantMessageId(messages, selected.id) == null -> null
    selected.isRetryableGenerationError() -> DesktopRegenerationAction.RETRY
    else -> DesktopRegenerationAction.REGENERATE
}

internal fun desktopVisibleMessages(messages: List<ChatMessage>, running: DesktopTaskEntry?): List<ChatMessage> =
    messages.filterNot { it.id == running?.targetMessageId }

internal fun desktopMessageMutationActionsAvailable(running: DesktopTaskEntry?): Boolean = running == null

/** Container-lifetime view state and draft persistence; DesktopTaskRuntime owns generation. */
internal class DesktopPrimaryChatController(
    private val characters: CharacterRepository,
    private val chats: ChatRepository,
    private val settings: SettingsRepository,
    private val models: EffectiveModelResolver,
    private val formats: FormatCardRepository,
    private val worldBooks: WorldBookRepository,
    private val sessionService: CharacterSessionService,
    val characterResources: DesktopCharacterResourceStore,
    private val modelRepository: ModelRepository? = null,
    private val catalogProvider: (String?) -> String? = { null },
    val taskRuntime: DesktopTaskRuntime,
    draftDispatcher: CoroutineDispatcher = Dispatchers.IO,
    draftWriter: suspend (String, String) -> Unit = chats::updateSessionDraft,
    private val sessionSearch: suspend (String) -> List<ChatSession> = chats::searchSessions,
    readingDispatcher: CoroutineDispatcher = Dispatchers.IO,
    readingWriter: suspend (ChatScrollPosition) -> Unit = chats::updateScrollPosition,
    private val afterWindowRead: suspend () -> Unit = {},
    val imageStore: DesktopChatImages? = null,
    val imagePicker: DesktopFilePicker = UnconfiguredDesktopFilePicker,
    val imageRegeneration: DesktopChatImageRegeneration? = null,
    val backgroundLibrary: DesktopCharacterBackgrounds? = null,
    val formatRepair: DesktopMessageFormatRepairController? = null,
    val voices: DesktopChatVoiceRuntime? = null,
    val residency: DesktopCharacterResidency? = null,
    val memory: DesktopMemoryController? = null,
    val rag: DesktopRagController? = null,
    val saveSlots: DesktopSaveSlotController? = null,
    val chatUi: DesktopChatUiController? = null,
    val maintenance: DesktopChatMaintenanceController? = null,
    private val sessionDeletion: (suspend (String) -> String?)? = null,
    private val sessionDeletionNotice: () -> String? = { null },
    private val createCharacterSession: suspend (String, CharacterGreetingChoice?) -> String = sessionService::createSessionForCharacter,
    private val alternativeRemoval: (suspend (ChatMessage, ChatMessage?, String) -> String?)? = null,
) {
    val canDeleteSessions: Boolean get() = sessionDeletion != null
    private val deletingSessions = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    suspend fun deleteSession(expected: DesktopPrimarySessionItem): Boolean {
        val deletion = sessionDeletion ?: return false
        var deleted = false
        guarded {
            draftLock.withLock { stateLock.withLock {
                check(!state.value.sessionSettingsSaving && !state.value.sessionSettingsDirty) { "请先保存或放弃会话设置草稿，再确认删除。" }
                check(state.value.sessions.any { it == expected }) { "会话列表已变化，请重新确认删除。" }
                synchronized(composerLock) { synchronized(readingLock) { deletingSessions += expected.id } }
                try {
                    draftPersistence.flush(expected.id)
                    readingPositions.flush(expected.id)
                    val warning = deletion(expected.id)
                    check(chats.getSession(expected.id) == null) { "未能确认会话删除结果，请刷新列表。" }
                    pendingBySession.remove(expected.id)
                    refreshSelection()
                    mutableState.update { it.copy(status = warning ?: "会话及其消息、存档和记忆已删除。", error = null) }
                    deleted = true
                } finally {
                    // Missing sessions remain blocked against stale viewport/composer callbacks.
                    if (chats.getSession(expected.id) != null) deletingSessions -= expected.id
                }
            } }
        }
        return deleted
    }
    private suspend fun <T> withMessageMutation(sessionId: String, messageId: String,
        retryAlternativeAdmission: Boolean = false, block: suspend () -> T): T {
        val mutation: suspend () -> T = {
            chats.getMessage(messageId, sessionId)?.let { memory?.service?.preserveActionProjectionBeforeMutation(it) }
            block()
        }
        var retries = 0
        while (true) {
            val result = try {
                if (voices == null) taskRuntime.withMessageMutation(sessionId, mutation)
                else voices.mutateMessage(sessionId, messageId) { taskRuntime.withMessageMutation(sessionId, mutation) }
            } catch (busy: DesktopDataOperationRejectedException) {
                if (!retryAlternativeAdmission || busy.reason != DesktopDataOperationRejectionReason.MAINTENANCE_BUSY ||
                    retries++ >= 15) throw busy
                // Both mutation owners have been released. Recheck the original confirmation on retry.
                delay(20)
                continue
            }
            memory?.sourceChanged(sessionId)
            return result
        }
    }

    private suspend fun <T> withNormalMessageMutation(sessionId: String, messageId: String, block: suspend () -> T): T {
        val mutation: suspend () -> T = {
            chats.getMessage(messageId, sessionId)?.let { memory?.service?.preserveActionProjectionBeforeMutation(it) }
            block()
        }
        val result = if (voices == null) taskRuntime.withMessageMutation(sessionId, mutation)
        else voices.mutateNormalMessage(sessionId, messageId) { taskRuntime.withMessageMutation(sessionId, mutation) }
        memory?.sourceChanged(sessionId)
        return result
    }

    private val pendingBySession = mutableMapOf<String, List<DesktopPendingImage>>()
    private val stateLock = Mutex()
    private val draftLock = Mutex()
    private val mutableState = MutableStateFlow(DesktopPrimaryChatState())
    val state: StateFlow<DesktopPrimaryChatState> = mutableState.asStateFlow()

    /** Only replace model projections; composing, reading and unsaved session edits keep their owners. */
    suspend fun observeModelChoices(expectedSessionId: String?) {
        try {
            models.observeConfiguration().collectLatest { configuration ->
                withContext(Dispatchers.IO) {
                    stateLock.withLock {
                        val session = state.value.selectedSession
                        if (session?.id != expectedSessionId) return@withLock
                        val effective = session?.let { configuration.chatModel(it.modelId) }
                        val status = session?.let { configuration.status(it.modelId) }
                        val diagnostic = session?.let {
                            desktopModelDiagnostic(it.modelId, effective, configuration.settings,
                                effective?.id?.let { modelRepository?.getModel(it) }, catalogProvider(effective?.sourcePresetKey))
                        }
                        val choices = configuration.chatModels.map { DesktopPrimaryChoice(it.id, it.desktopAccountLabel()) }
                        val identities = desktopEffectiveModels(configuration)
                        mutableState.update { current ->
                            if (current.selectedSession != session) current else current.copy(
                                modelChoices = choices, effectiveModels = identities,
                                modelUsable = status?.isUsable ?: false, modelDiagnostic = diagnostic,
                                configurationMessage = status?.errors?.firstOrNull() ?: if (session == null) "Select or create a session" else null,
                                modelChoicesReadFailed = false,
                            )
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            mutableState.update { if (it.selectedSession?.id == expectedSessionId)
                it.copy(modelChoicesReadFailed = true) else it }
        }
    }

    fun retryModelChoices() {
        mutableState.update { it.copy(modelChoicesObservationRevision = it.modelChoicesObservationRevision + 1) }
    }
    private var settingsBaseline: ChatSession? = null
    // Short, non-suspending draft transitions only. The existing stateLock owns async selection/save.
    private val sessionSettingsLock = Any()
    private val sessionSaveGeneration = AtomicLong()
    private var pendingSessionSettingsLeave: (suspend () -> Unit)? = null
    private var sessionSettingsLeavesInProgress = 0
    val savedBodySearch = DesktopChatSearchController(DesktopChatBodySearch(chats))
    val sessionTextSearch = DesktopSessionTextSearchController(DesktopSessionMetadataSearch(chats, characters, settings))
    private val searchGeneration = AtomicLong()
    private val composerLock = Any()
    private var pendingComposerClear: DesktopDraftRevision? = null
    private val draftPersistence = DesktopChatDraftPersistence(draftWriter, draftDispatcher, ::onDraftResult)
    private val readingLock = Any()
    private val readingPositions: DesktopChatReadingPositionWriter = DesktopChatReadingPositionWriter(chats::getScrollPosition, readingWriter,
        dispatcher = readingDispatcher, onResult = ::onReadingResult)

    fun updateMessageWindowAnchor(sessionId: String, anchor: String?) = synchronized(readingLock) {
        mutableState.update { current ->
            if (current.selectedSession?.id == sessionId && anchor != current.messageWindowAnchorId &&
                current.messages.any { it.id == anchor }) current.copy(messageWindowAnchorId = anchor,
                messageWindowRevision = current.messageWindowRevision + 1) else current
        }
    }

    fun submitReadingPosition(snapshot: ChatScrollPosition): ChatScrollPosition? = synchronized(readingLock) {
        if (snapshot.sessionId in deletingSessions) return@synchronized null
        // The outgoing list may still report its old viewport while the new page enters composition.
        // It must not replace the immutable target of an explicit source-message navigation.
        if (state.value.messageRevealRequest?.let { it.pending && it.position.sessionId == snapshot.sessionId } == true)
            return@synchronized null
        updateMessageWindowAnchor(snapshot.sessionId, snapshot.anchorMessageId)
        readingPositions.submit(snapshot)?.also { accepted ->
            mutableState.update { if (it.selectedSession?.id == accepted.sessionId)
                it.copy(viewportRestorePosition = accepted) else it }
        }
    }

    fun completeMessageReveal(requestId: String) = synchronized(readingLock) {
        mutableState.update { current ->
            val request = current.messageRevealRequest
            if (request != null && request.requestId == requestId && request.position.sessionId == current.selectedSession?.id)
                current.copy(messageRevealRequest = request.copy(pending = false)) else current
        }
    }

    private fun onReadingResult(saved: ChatScrollPosition, successful: Boolean) = synchronized(readingLock) {
        mutableState.update { current ->
            if (current.selectedSession?.id != saved.sessionId) current else current.copy(
                readingPosition = if (successful && saved.capturedAt > (current.readingPosition?.capturedAt ?: Long.MIN_VALUE))
                    saved else current.readingPosition,
                readingPositionError = if (!successful) true
                    else if (saved.capturedAt >= (readingPositions.latestPosition(saved.sessionId)?.capturedAt ?: 0)) false
                    else current.readingPositionError,
            )
        }
    }

    suspend fun persistReadingPosition(snapshot: ChatScrollPosition) {
        try {
            readingPositions.await(submitReadingPosition(snapshot))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: DesktopReadingPositionPersistenceException) { /* onReadingResult owns the session-specific indicator. */ }
    }

    suspend fun screenshotTimeline(): List<ChatMessage> {
        val sessionId = checkNotNull(state.value.selectedSession?.id)
        val messages = chats.getMessagesReadOnly(sessionId)
        check(state.value.selectedSession?.id == sessionId)
        return messages
    }
    /** Audio is not screenshot content. Verify only the captured visual message identities. */
    suspend fun verifyScreenshotMessages(expected: List<ChatMessage>) {
        val sessionId = checkNotNull(state.value.selectedSession?.id) { "SCREENSHOT_SESSION" }
        check(expected.isNotEmpty() && expected.all { it.sessionId == sessionId }) { "SCREENSHOT_SESSION" }
        val timeline = chats.getMessagesReadOnly(sessionId)
        val positions = expected.map { message -> timeline.indexOfFirst { it.id == message.id } }
        check(positions.all { it >= 0 } && positions.zipWithNext().all { (a, b) -> a < b }) { "SCREENSHOT_ORDER" }
        expected.forEach {
            check(chats.getMessage(it.id, sessionId) == it) { "SCREENSHOT_VERSION" }
        }
        check(state.value.selectedSession?.id == sessionId) { "SCREENSHOT_SESSION" }
    }

    fun dismissStatus(expected: String) { mutableState.update { if (it.status == expected) it.copy(status = null) else it } }

    suspend fun refresh() = guarded {
        if (blockDuringSessionSave()) return@guarded
        stateLock.withLock { refreshSelection(); sessionDeletionNotice()?.let { message -> mutableState.update { it.copy(status = message) } } }
    }

    /** Caller owns stateLock, including the save's post-commit presentation refresh. */
    private suspend fun refreshSelection() {
        val characterItems = characters.getAll().map { DesktopPrimaryChoice(it.id, it.name) }
        val allSessions = sessionItems(characterItems, "")
        val sessions = if (state.value.sessionQuery.isBlank()) allSessions else
            sessionItems(characterItems, state.value.sessionQuery)
        val selectedId = state.value.selectedSession?.id
            ?.takeIf { id -> allSessions.any { it.id == id } }
            ?: allSessions.firstOrNull()?.id
        if (state.value.selectedSession?.id != null && selectedId != state.value.selectedSession?.id && memory?.state?.value?.dirty == true) {
            mutableState.update { it.copy(characters = characterItems, sessions = sessions, error = "原会话已不可用；记忆编辑草稿已保留，请先处理草稿") }
            return
        }
        if (selectedId == null) {
            synchronized(sessionSettingsLock) {
                if (state.value.sessionSettingsDirty || state.value.sessionSettingsSaving) {
                    mutableState.update { it.copy(error = "会话已不可用；设置草稿已保留") }
                } else {
                    settingsBaseline = null
                    mutableState.value = DesktopPrimaryChatState(
                        characters = characterItems, sessions = sessions, sessionQuery = state.value.sessionQuery,
                    )
                }
            }
        } else {
            loadSelection(selectedId, characterItems, sessions, preserveWindow = true)
        }
    }

    suspend fun searchSessions(query: String) = guarded {
        val generation = searchGeneration.incrementAndGet()
        stateLock.withLock {
            val characterItems = characters.getAll().map { DesktopPrimaryChoice(it.id, it.name) }
            val sessions = sessionItems(characterItems, query)
            if (generation == searchGeneration.get()) {
                mutableState.update { it.copy(characters = characterItems, sessions = sessions, sessionQuery = query) }
            }
        }
    }

    suspend fun selectSession(id: String): Unit = guarded {
        val generation = sessionSaveGeneration.get()
        if (blockDuringSessionSave()) return@guarded
        if (state.value.selectedSession?.id != id && memory?.deferNavigationIfDirty { selectSession(id) } == true) return@guarded
        if (state.value.sessionSettingsDirty && state.value.selectedSession?.id != id) {
            requestSessionSettingsLeave { selectSession(id) }
            return@guarded
        }
        draftLock.withLock {
            stateLock.withLock selection@ {
                if (generation != sessionSaveGeneration.get()) {
                    mutableState.update { it.copy(status = "保存期间的切换请求未执行，请重新选择会话") }
                    return@selection
                }
                if (state.value.selectedSession?.id != id && deferSessionSettingsLeave { selectSession(id) }) return@selection
                val characterItems = characters.getAll().map { DesktopPrimaryChoice(it.id, it.name) }
                val allSessions = sessionItems(characterItems, "")
                val sessions = sessionItems(characterItems, state.value.sessionQuery)
                require(allSessions.any { it.id == id }) { "Session no longer exists" }
                loadSelection(id, characterItems, sessions, preserveWindow = false)
            }
        }
    }

    fun selectSessionGreeting(choice: CharacterGreetingChoice) {
        mutableState.update { current ->
            val pending = current.greetingSelection
            if (pending == null || pending.submitting || choice !in pending.choices) current
            else current.copy(greetingSelection = pending.copy(selected = choice, requestId = UUID.randomUUID().toString(), submissionId = null), error = null)
        }
    }

    fun cancelSessionGreeting() {
        mutableState.update { if (it.greetingSelection?.submitting == true) it else it.copy(greetingSelection = null, error = null) }
    }

    suspend fun confirmSessionGreeting(): String? {
        val before = state.value
        val pending = before.greetingSelection?.takeUnless { it.submitting } ?: return null
        val previousSession = before.selectedSession?.id
        if (!mutableState.compareAndSet(before, before.copy(greetingSelection = pending.copy(submitting = true), error = null))) return null
        createSession(pending.cardId, pending.selected, pending.requestId)
        return state.value.selectedSession?.takeIf { it.id != previousSession && it.characterCardId == pending.cardId }?.id
    }

    /** One completion signal survives Memory/settings deferral; only the shell consumes it. */
    fun consumeGreetingSessionCreated(id: String): Boolean {
        while (true) {
            val before = state.value
            if (before.completedGreetingSessionId != id) return false
            if (mutableState.compareAndSet(before, before.copy(completedGreetingSessionId = null))) {
                return before.selectedSession?.id == id
            }
        }
    }

    private fun greetingRequestCurrent(requestId: String?, choice: CharacterGreetingChoice?): Boolean {
        if (requestId == null) return true // Original non-chooser creation path.
        val pending = state.value.greetingSelection
        if (pending?.requestId == requestId && pending.selected == choice) return true
        mutableState.update { it.copy(status = "旧开场选择已取消或更改，本次新建未执行。") }
        return false
    }

    /** Each actual continuation owns its submission state through service IO, not just its caller. */
    private fun reserveGreetingSubmission(requestId: String, choice: CharacterGreetingChoice?, submissionId: String): Boolean {
        while (true) {
            val before = state.value
            val pending = before.greetingSelection
            if (pending == null || pending.requestId != requestId || pending.selected != choice) {
                mutableState.update { it.copy(status = "旧开场选择已取消或更改，本次新建未执行。") }
                return false
            }
            if (mutableState.compareAndSet(before, before.copy(greetingSelection = pending.copy(
                submitting = true, submissionId = submissionId)))) return true
        }
    }

    private fun releaseGreetingSubmission(requestId: String, submissionId: String) {
        mutableState.update { current ->
            val pending = current.greetingSelection
            if (pending != null && pending.requestId == requestId && pending.submissionId == submissionId)
                current.copy(greetingSelection = pending.copy(submitting = false, submissionId = null)) else current
        }
    }

    suspend fun createSession(characterId: String) = createSession(characterId, null, null)

    private suspend fun createSession(characterId: String, greetingChoice: CharacterGreetingChoice?,
        requestId: String?): Unit = guarded {
        if (requestId == null && state.value.greetingSelection?.submitting == true) return@guarded
        val submissionId = UUID.randomUUID().toString()
        if (requestId != null && !reserveGreetingSubmission(requestId, greetingChoice, submissionId)) return@guarded
        try {
            if (!greetingRequestCurrent(requestId, greetingChoice)) return@guarded
            val generation = sessionSaveGeneration.get()
            if (blockDuringSessionSave()) return@guarded
            if (memory?.deferNavigationIfDirty { createSession(characterId, greetingChoice, requestId) } == true) return@guarded
            if (state.value.sessionSettingsDirty) {
                requestSessionSettingsLeave { createSession(characterId, greetingChoice, requestId) }
                return@guarded
            }
            draftLock.withLock { stateLock.withLock creation@ {
                if (generation != sessionSaveGeneration.get()) {
                    mutableState.update { it.copy(status = "保存期间的新建请求未执行，请完成后重试") }
                    return@creation
                }
                if (!greetingRequestCurrent(requestId, greetingChoice)) return@creation
                if (deferSessionSettingsLeave { createSession(characterId, greetingChoice, requestId) }) return@creation
                val card = requireNotNull(characters.getById(characterId)) { "Character no longer exists" }
                val modelStatus = models.status(settings.getAppSettings())
                if (!modelStatus.isUsable) {
                    val message = modelStatus.errors.firstOrNull() ?: "Configure a usable chat model"
                    mutableState.update {
                        it.copy(
                            configurationMessage = if (it.selectedSession == null) message else it.configurationMessage,
                            error = message,
                        )
                    }
                    return@creation
                }
                val choices = CharacterGreetingPolicy.choices(card)
                if (greetingChoice == null && choices.size > 1) {
                    mutableState.update { it.copy(greetingSelection = DesktopSessionGreetingSelection(card.id, card.name, choices, choices.first()), error = null) }
                    return@creation
                }
                // Refresh stale chooser contents before the shared service's final pre-write check.
                if (greetingChoice != null && greetingChoice !in choices) {
                    mutableState.update { it.copy(greetingSelection = DesktopSessionGreetingSelection(card.id, card.name, choices, choices.first()),
                        error = "开场内容已变化，请重新选择后创建会话。") }
                    return@creation
                }
                if (!greetingRequestCurrent(requestId, greetingChoice)) return@creation
                val id = createCharacterSession(characterId, greetingChoice)
                mutableState.update { it.copy(greetingSelection = null) }
                searchGeneration.incrementAndGet()
                val characterItems = characters.getAll().map { DesktopPrimaryChoice(it.id, it.name) }
                val sessions = sessionItems(characterItems, "")
                mutableState.update {
                    it.copy(sessionQuery = "", sessions = sessions)
                }
                loadSelection(id, characterItems, sessions, preserveWindow = false)
                if (requestId != null) mutableState.update { it.copy(completedGreetingSessionId = id) }
            } }
        } finally {
            if (requestId != null) releaseGreetingSubmission(requestId, submissionId)
        }
    }

    suspend fun loadOlder() = guarded {
        moveMessageWindow(older = true)
    }

    suspend fun loadNewer() = guarded {
        moveMessageWindow(older = false)
    }

    private suspend fun moveMessageWindow(older: Boolean) {
        stateLock.withLock {
            val current = state.value
            val id = current.selectedSession?.id ?: return@withLock
            if (if (older) !current.hasOlderMessages else !current.hasNewerMessages) return@withLock
            val boundary = (if (older) current.messages.firstOrNull() else current.messages.lastOrNull())?.id ?: return@withLock
            val adjacent = if (older) chats.getOlderMessagePage(id, boundary) else chats.getNewerMessagePage(id, boundary)
            val target = (if (older) adjacent.messages.lastOrNull() else adjacent.messages.firstOrNull())?.id ?: boundary
            val page = chats.getInitialMessagePage(id, target)
            synchronized(readingLock) {
                val visibleAnchor = state.value.messageWindowAnchorId?.takeIf { anchor -> page.messages.any { it.id == anchor } }
                applyMessageWindow(page, visibleAnchor ?: boundary.takeIf { b -> page.messages.any { it.id == b } } ?: target)
            }
        }
    }

    private fun applyMessageWindow(page: ChatMessagePage, anchor: String?, preserveViewport: Boolean = true,
        reveal: Boolean = false) {
        mutableState.update { it.copy(messages = page.messages, hasOlderMessages = page.hasOlder,
            hasNewerMessages = page.hasNewer, totalMessageCount = page.totalMessageCount, error = null,
            viewportRestorePosition = anchor?.let { target -> ChatScrollPosition(it.selectedSession!!.id, target,
                page.messages.indexOfFirst { message -> message.id == target }.coerceAtLeast(0),
                if (preserveViewport && it.viewportRestorePosition?.anchorMessageId == target) it.viewportRestorePosition.scrollOffset else 0, 0) },
            messageRevealRequest = if (reveal && anchor != null) DesktopMessageRevealRequest(ChatScrollPosition(
                it.selectedSession!!.id, anchor, page.messages.indexOfFirst { message -> message.id == anchor }, 0, 0))
                else it.messageRevealRequest,
            messageWindowAnchorId = anchor, messageWindowRevision = it.messageWindowRevision + 1) }
    }

    suspend fun loadFirstMessageWindow(sessionId: String): String? = replaceReadingWindow(sessionId, first = true)
    suspend fun loadLatestMessageWindow(sessionId: String): String? = replaceReadingWindow(sessionId, first = false)

    /** Navigate within the bounded reading window without replacing the composer or loading all history. */
    suspend fun openSavedBodySearchResult(request: DesktopChatSearchNavigation): Boolean {
        val generation = sessionSaveGeneration.get()
        var found = false
        guarded {
            if (!request.isCurrent() || state.value.sessionSettingsSaving) return@guarded
            draftLock.withLock {
                stateLock.withLock selection@ {
                    val id = request.targetSessionId
                    if (!request.isCurrent() || generation != sessionSaveGeneration.get()) return@selection
                    if (state.value.selectedSession?.id != id &&
                        (state.value.sessionSettingsDirty || searchHasMemoryEditor())) return@selection
                    val characterItems = characters.getAll().map { DesktopPrimaryChoice(it.id, it.name) }
                    val sessions = sessionItems(characterItems, state.value.sessionQuery)
                    val guardedRequest = request.copy(
                        isCurrent = { request.isCurrent() && generation == sessionSaveGeneration.get() },
                        publishIfCurrent = { publish -> request.publishIfCurrent {
                            if (generation == sessionSaveGeneration.get()) publish() else false
                        } })
                    found = loadSelection(id, characterItems, sessions, preserveWindow = false,
                        searchNavigation = guardedRequest)
                }
            }
        }
        return found
    }

    private fun searchHasMemoryEditor(): Boolean = memory?.state?.value?.let {
        it.dirty || it.editingNode != null || it.headDraft != null
    } == true

    suspend fun revealMessage(sessionId: String, messageId: String): Boolean {
        var found = false
        guarded {
            stateLock.withLock {
                if (state.value.selectedSession?.id != sessionId) return@withLock
                val message = chats.getMessage(messageId, sessionId) ?: return@withLock
                if (message.sessionId != sessionId) return@withLock
                val page = chats.getInitialMessagePage(sessionId, messageId)
                if (page.messages.none { it.id == messageId }) return@withLock
                synchronized(readingLock) { applyMessageWindow(page, messageId, preserveViewport = false, reveal = true) }
                found = true
            }
        }
        return found
    }

    suspend fun sessionImageGallery(sessionId: String): DesktopSessionImageGallerySnapshot =
        DesktopSessionImageGallery(chats).read(sessionId)

    private suspend fun replaceReadingWindow(sessionId: String, first: Boolean): String? {
        var target: String? = null
        guarded {
            stateLock.withLock {
                if (state.value.selectedSession?.id != sessionId) return@withLock
                val anchor = if (first) chats.getFirstMessageId(sessionId) else null
                val page = chats.getInitialMessagePage(sessionId, anchor)
                target = if (first) page.messages.firstOrNull()?.id else page.messages.lastOrNull()?.id
                synchronized(readingLock) { applyMessageWindow(page, target, preserveViewport = false) }
            }
        }
        return target
    }

    suspend fun refreshAfterPersistedUser(sessionId: String, messageId: String) = guarded {
        stateLock.withLock {
            if (state.value.selectedSession?.id != sessionId || state.value.messages.any { it.id == messageId }) return@withLock
            val message = chats.getMessage(messageId, sessionId) ?: error("新消息暂时无法读取")
            check(message.role == MessageRole.USER && message.sessionId == sessionId)
            val count = chats.getInitialMessagePage(sessionId).totalMessageCount
            // Only append to a live tail. A historical reading window retains its page and anchor.
            // Read the durable entity, never a task/log preview, and leave composer/settings untouched.
            mutableState.update { current ->
                if (current.selectedSession?.id != sessionId || current.messages.any { it.id == messageId }) current
                else current.copy(
                    messages = if (current.hasNewerMessages) current.messages else current.messages + message,
                    totalMessageCount = count,
                )
            }
        }
    }

    suspend fun refreshAfterTerminalTask(sessionId: String) = guarded {
        stateLock.withLock {
            val current = state.value
            val characterItems = characters.getAll().map { DesktopPrimaryChoice(it.id, it.name) }
            val sessions = sessionItems(characterItems, state.value.sessionQuery)
            if (current.selectedSession?.id == sessionId) {
                loadSelection(sessionId, characterItems, sessions, preserveWindow = true)
            } else {
                mutableState.update { it.copy(characters = characterItems, sessions = sessions) }
            }
        }
    }

    suspend fun togglePin(id: String) = guarded {
        val pinned = state.value.sessions.firstOrNull { it.id == id }?.pinned ?: return@guarded
        if (pinned) chats.unpinSession(id) else chats.pinSession(id)
        refresh()
        mutableState.update { it.copy(status = "Session pin saved") }
    }

    suspend fun setDisplayTitle(id: String, title: String) = guarded {
        chats.updateSessionDisplayTitle(id, title)
        refresh()
    }

    suspend fun setNarrativeMode(id: String, mode: ChatNarrativeMode) = guarded {
        check(state.value.selectedSession?.id == id) { "请重新选择当前会话" }
        val saved = chats.setNarrativeMode(id, mode)
        mutableState.update { current ->
            if (current.selectedSession?.id != id) current else current.copy(
                selectedSession = current.selectedSession?.copy(narrativeMode = saved.narrativeMode),
                status = "下一次回复采用${mode.label}",
            )
        }
    }

    fun editSessionSettings(change: (ChatSession) -> ChatSession) = synchronized(sessionSettingsLock) {
        mutableState.update {
            val changed = it.sessionSettingsDraft?.let(change)
            it.copy(sessionSettingsDraft = changed,
                sessionSettingsDirty = changed != null && (changed.withNormalizedVoiceLanguage() != settingsBaseline?.withNormalizedVoiceLanguage() ||
                    it.sessionReplyLengthInput != settingsBaseline?.replyLength?.toString()), error = null)
        }
    }

    fun editSessionReplyLengthInput(value: String) = synchronized(sessionSettingsLock) {
        mutableState.update { current ->
            val valid = value.toIntOrNull()?.takeIf { it > 0 }
            val draft = current.sessionSettingsDraft?.let { if (valid == null) it else it.copy(replyLength = valid) }
            current.copy(sessionReplyLengthInput = value, sessionSettingsDraft = draft,
                sessionSettingsDirty = draft != null && (draft.withNormalizedVoiceLanguage() != settingsBaseline?.withNormalizedVoiceLanguage() ||
                    value != settingsBaseline?.replyLength?.toString()), error = null)
        }
    }

    fun discardSessionSettings() = synchronized(sessionSettingsLock) {
        if (blockDuringSessionSave()) return@synchronized
        mutableState.update { it.copy(sessionSettingsDraft = settingsBaseline,
            sessionReplyLengthInput = settingsBaseline?.replyLength?.toString().orEmpty(),
            sessionSettingsDirty = false) }
    }

    suspend fun requestSessionSettingsLeave(action: suspend () -> Unit) {
        if (memory?.deferNavigationIfDirty { requestSessionSettingsLeave(action) } == true) return
        val leave = synchronized(sessionSettingsLock) {
            if (blockDuringSessionSave()) return
            if (state.value.sessionSettingsDirty) {
                pendingSessionSettingsLeave = action
                mutableState.update { it.copy(sessionSettingsLeavePrompt = true) }
                false
            } else {
                sessionSettingsLeavesInProgress++
                true
            }
        }
        if (leave) performSessionSettingsLeave(action)
    }

    // Navigation already holding stateLock may queue a prompt, but must never invoke navigation
    // recursively under that non-reentrant mutex if a concurrent discard just cleared dirty.
    private fun deferSessionSettingsLeave(action: suspend () -> Unit): Boolean = synchronized(sessionSettingsLock) {
        if (!state.value.sessionSettingsDirty) return@synchronized false
        pendingSessionSettingsLeave = action
        mutableState.update { it.copy(sessionSettingsLeavePrompt = true) }
        true
    }

    fun continueSessionSettingsEditing() = synchronized(sessionSettingsLock) {
        pendingSessionSettingsLeave = null
        mutableState.update { it.copy(sessionSettingsLeavePrompt = false) }
    }

    suspend fun resolveSessionSettingsLeave(save: Boolean) {
        val (action, sourceSessionId) = synchronized(sessionSettingsLock) {
            if (blockDuringSessionSave()) return
            (pendingSessionSettingsLeave ?: return) to state.value.selectedSession?.id
        }
        if (save) {
            if (!saveSessionSettings()) return
        } else discardSessionSettings()
        synchronized(sessionSettingsLock) {
            if (blockDuringSessionSave() || (save && state.value.error != null) || state.value.sessionSettingsDirty ||
                pendingSessionSettingsLeave !== action || state.value.selectedSession?.id != sourceSessionId) return
            pendingSessionSettingsLeave = null
            mutableState.update { it.copy(sessionSettingsLeavePrompt = false) }
            sessionSettingsLeavesInProgress++
        }
        performSessionSettingsLeave(action)
    }

    private suspend fun performSessionSettingsLeave(action: suspend () -> Unit) {
        try { action() }
        finally { synchronized(sessionSettingsLock) { sessionSettingsLeavesInProgress-- } }
    }

    private fun blockDuringSessionSave(): Boolean {
        if (!state.value.sessionSettingsSaving) return false
        mutableState.update { it.copy(status = "会话设置正在保存，请完成后重试此操作") }
        return true
    }

    /** No queued save: direct callers have the same admission rule as the disabled UI button. */
    suspend fun saveSessionSettings(): Boolean {
        if (!stateLock.tryLock()) {
            mutableState.update { it.copy(status = "会话正在加载或保存，请稍后重试") }
            return false
        }
        var sessionId: String? = null
        var committed = false
        try {
            val (baseline, submitted) = synchronized(sessionSettingsLock) {
                if (sessionSettingsLeavesInProgress != 0) {
                    mutableState.update { it.copy(status = "正在离开会话设置，请完成后重试保存") }
                    return false
                }
                val current = state.value
                if (current.sessionReplyLengthInput.toIntOrNull()?.let { it > 0 } != true) {
                    mutableState.update { it.copy(error = "Reply length must be positive") }
                    return false
                }
                val baseline = settingsBaseline ?: return false
                val draft = current.sessionSettingsDraft ?: return false
                check(baseline.id == draft.id && current.selectedSession?.id == draft.id)
                draft.imageBatchPreferences.validationError()?.let { failure ->
                    mutableState.update { it.copy(error = failure) }
                    return false
                }
                sessionId = draft.id
                sessionSaveGeneration.incrementAndGet()
                mutableState.update { it.copy(sessionSettingsSaving = true, error = null, status = null) }
                baseline to current
            }
            val draft = requireNotNull(submitted.sessionSettingsDraft)
            val saved = chats.saveSessionSettingsDraft(baseline, draft.withNormalizedVoiceLanguage())
            // Acknowledge durable success before any further suspension. Only edits after submission
            // override saved fields; preserve the raw language/reply input still being edited.
            synchronized(sessionSettingsLock) {
                if (state.value.selectedSession?.id == sessionId) {
                    settingsBaseline = saved
                    mutableState.update { current ->
                        val latestDraft = requireNotNull(current.sessionSettingsDraft)
                        val reconciled = mergeSettingsDraft(ChatSession.serializer(), draft, latestDraft, saved)
                        val reply = if (current.sessionReplyLengthInput == submitted.sessionReplyLengthInput)
                            saved.replyLength.toString() else current.sessionReplyLengthInput
                        current.copy(selectedSession = saved, sessionSettingsDraft = reconciled,
                            sessionReplyLengthInput = reply,
                            sessionSettingsDirty = reconciled.withNormalizedVoiceLanguage() != saved.withNormalizedVoiceLanguage() ||
                                reply != saved.replyLength.toString(),
                            status = "Session settings saved", error = null)
                    }
                }
                committed = true
            }
            val modelStatus = models.status(saved.modelId, settings.getAppSettings())
            mutableState.update { if (it.selectedSession?.id != sessionId) it else it.copy(
                modelUsable = modelStatus.isUsable, configurationMessage = modelStatus.errors.firstOrNull()) }
            if (state.value.selectedSession?.id == sessionId) refreshSelection()
        } catch (cancelled: CancellationException) {
            synchronized(sessionSettingsLock) {
                pendingSessionSettingsLeave = null
                mutableState.update { it.copy(sessionSettingsLeavePrompt = false,
                    error = if (committed) "设置已保存；后续刷新已取消，请重新检查后离开"
                        else "保存等待已取消；未确认保存完成，草稿已保留，请检查后重试") }
            }
            throw cancelled
        } catch (failure: Throwable) {
            synchronized(sessionSettingsLock) {
                pendingSessionSettingsLeave = null
                mutableState.update { it.copy(sessionSettingsLeavePrompt = false,
                    error = failure.message ?: failure::class.simpleName) }
            }
            return false
        } finally {
            synchronized(sessionSettingsLock) {
                mutableState.update { it.copy(sessionSettingsSaving = false) }
            }
            stateLock.unlock()
        }
        return committed && state.value.error == null
    }

    /** Capture the session and latest edit before returning; the application writer owns persistence. */
    fun editComposer(text: String) {
        synchronized(composerLock) {
            val id = state.value.selectedSession?.id ?: return
            if (id in deletingSessions) return
            pendingComposerClear = null
            try {
                draftPersistence.submit(id, text)
                mutableState.update { it.copy(composerDraft = text, error = null) }
            } catch (_: IllegalStateException) {
                mutableState.update { it.copy(composerDraft = text, error = "Chat draft persistence is closing") }
            }
        }
    }

    /** A suspended choice lookup must never write into a newer session or replace a newer draft. */
    internal fun editComposerIfCurrent(sessionId: String?, before: String, after: String): Boolean = synchronized(composerLock) {
        if (sessionId == null || state.value.selectedSession?.id != sessionId || state.value.composerDraft != before)
            return@synchronized false
        try {
            draftPersistence.submit(sessionId, after)
            pendingComposerClear = null
            mutableState.update { it.copy(composerDraft = after, error = null) }
            true
        } catch (_: IllegalStateException) {
            mutableState.update { it.copy(error = "Chat draft persistence is closing") }
            false
        }
    }

    internal suspend fun actionChoiceForDraft(expected: ChatMessage, choice: DesktopActionChoice): String? {
        var result: String? = null
        guarded { stateLock.withLock {
            check(state.value.selectedSession?.id == expected.sessionId &&
                chats.getMessage(expected.id, expected.sessionId) == expected) { "行动选项已变化，请重新选择" }
            result = desktopActionChoices(expected).firstOrNull { it == choice }?.text
            check(result != null) { "行动选项已变化，请重新选择" }
        } }
        return result
    }

    suspend fun setCharacterEnabled(expectedSessionId: String, cardId: String, personId: String, enabled: Boolean) = guarded {
        if (blockDuringSessionSave()) return@guarded
        val change: suspend () -> Unit = {
            taskRuntime.withMessageMutation(expectedSessionId) {
                stateLock.withLock {
                    check(state.value.selectedSession?.id == expectedSessionId) { "会话已变化，请重新选择人物" }
                    val session = requireNotNull(chats.getSession(expectedSessionId))
                    check(session.characterCardId == cardId) { "角色卡已变化，请重新选择人物" }
                    val card = requireNotNull(characters.getById(cardId))
                    val next = com.example.chatbar.domain.chat.SessionCharacterParticipationPolicy.change(session, card, personId, enabled)
                    chats.saveSessionSettingsDraft(session, next)
                    refreshSelection()
                }
            }
        }
        if (voices == null) change() else voices.withCharacterParticipationChange(expectedSessionId, change)
    }

    /** Optional flush for tests/callers; normal UI edits already schedule their own persistence. */
    suspend fun persistComposer() = guarded {
        state.value.selectedSession?.id?.let { draftPersistence.flush(it) }
    }

    /** Archive preparation must observe a failed persistence instead of exporting older text. */
    internal suspend fun flushComposerForSnapshot() {
        draftPersistence.drain()
        readingPositions.drain()
    }

    suspend fun closeDraftPersistence(timeoutMillis: Long = 10_000L) {
        savedBodySearch.closeAndDrain()
        sessionTextSearch.closeAndDrain()
        var readingFailure: DesktopReadingPositionPersistenceException? = null
        try { readingPositions.closeAndDrain(timeoutMillis) }
        catch (failure: DesktopReadingPositionPersistenceException) { readingFailure = failure }
        try { draftPersistence.closeAndDrain(timeoutMillis) }
        catch (failure: Throwable) { readingFailure?.let(failure::addSuppressed); throw failure }
        readingFailure?.let { throw it }
    }

    suspend fun pickImage() = guarded {
        val sessionId = state.value.selectedSession?.id ?: return@guarded
        val paths = imagePicker.pickOpenFiles(DesktopFileType("图片", listOf("png", "apng", "jpg", "jpeg", "webp", "gif")))
        if (paths.isNotEmpty()) receiveImagesForSession(DesktopImageIngress(paths), sessionId)
    }

    suspend fun receiveImages(input: DesktopImageIngress) = guarded {
        val sessionId = state.value.selectedSession?.id ?: return@guarded
        receiveImagesForSession(input, sessionId)
    }

    private suspend fun receiveImagesForSession(input: DesktopImageIngress, sessionId: String) {
        val store = requireNotNull(imageStore)
        val prepared = kotlinx.coroutines.withContext(Dispatchers.IO) {
            input.paths.map { store.prepare(it) } + listOfNotNull(input.raster?.let { store.prepareBytes(it) })
        }
        stateLock.withLock {
            val pending = pendingBySession[sessionId].orEmpty()
            pendingBySession[sessionId] = pending + prepared
            mutableState.update { if (it.selectedSession?.id == sessionId) it.copy(pendingImages = pending + prepared, error = null) else it }
        }
    }

    suspend fun reorderPendingImage(id: String, to: Int) = stateLock.withLock {
        val session = state.value.selectedSession ?: return@withLock
        val pending = pendingBySession[session.id].orEmpty().toMutableList()
        val from = pending.indexOfFirst { it.id == id }
        if (from < 0 || to !in pending.indices) return@withLock
        pending.add(to, pending.removeAt(from))
        pendingBySession[session.id] = pending
        mutableState.update { it.copy(pendingImages = pending, error = null) }
    }

    fun imageIngressFailure() { mutableState.update { it.copy(error = "图片附件无法读取；原有附件保留") } }

    suspend fun removePendingImage(id: String) = stateLock.withLock {
        val session = state.value.selectedSession ?: return@withLock
        val pending = pendingBySession[session.id].orEmpty().filterNot { it.id == id }
        pendingBySession[session.id] = pending
        mutableState.update { it.copy(pendingImages = pending, error = null) }
    }

    suspend fun selectSessionBackground(reference: String) = guarded {
        val session = state.value.selectedSession ?: return@guarded
        val card = state.value.selectedCharacter?.takeIf { it.id == session.characterCardId } ?: return@guarded
        val gallery = requireNotNull(backgroundLibrary).catalog(card.id)
        require(reference in gallery.images || reference == card.chatBackground)
        requireNotNull(imageStore).selectBackgroundReference(session.id, reference)
        val saved = requireNotNull(chats.getSession(session.id))
        stateLock.withLock {
            if (state.value.selectedSession?.id == session.id) {
                settingsBaseline = settingsBaseline?.copy(chatBackground = saved.chatBackground)
                mutableState.update { it.copy(selectedSession = saved,
                    sessionSettingsDraft = it.sessionSettingsDraft?.copy(chatBackground = saved.chatBackground)) }
            }
        }
    }

    suspend fun chooseSessionBackground(clear: Boolean = false) = guarded {
        val session = state.value.selectedSession ?: return@guarded
        val bytes = if (clear) null else {
            val path = imagePicker.pickOpenFile(DesktopFileType("会话背景", listOf("png", "jpg", "jpeg", "webp"))) ?: return@guarded
            kotlinx.coroutines.withContext(Dispatchers.IO) { requireNotNull(imageStore).prepare(path).bytes }
        }
        val card = state.value.selectedCharacter?.takeIf { it.id == session.characterCardId }
        val library = backgroundLibrary
        val cleanupWarning = if (clear || (card != null && library != null)) {
            val reference = bytes?.let { requireNotNull(library).import(requireNotNull(card).id, it) }
            requireNotNull(imageStore).selectBackgroundReference(session.id, reference)
            null
        } else requireNotNull(imageStore).replaceBackground(session.id, bytes)
        val saved = requireNotNull(chats.getSession(session.id))
        stateLock.withLock {
            if (state.value.selectedSession?.id == session.id) {
                settingsBaseline = settingsBaseline?.copy(chatBackground = saved.chatBackground)
                mutableState.update { it.copy(selectedSession = saved, status = cleanupWarning,
                    sessionSettingsDraft = it.sessionSettingsDraft?.copy(chatBackground = saved.chatBackground)) }
            }
        }
    }

    suspend fun prepareSessionPlayerAvatar(): Pair<String, ByteArray>? {
        var selected: Pair<String, ByteArray>? = null
        guarded {
            val session = state.value.selectedSession ?: return@guarded
            val path = imagePicker.pickOpenFile(DesktopFileType("会话玩家头像", listOf("png", "jpg", "jpeg", "webp", "gif"))) ?: return@guarded
            val original = withContext(Dispatchers.IO) { requireNotNull(imageStore).prepare(path).bytes }
            if (state.value.selectedSession?.id == session.id) selected = session.id to original
        }
        return selected
    }

    suspend fun chooseSessionPlayerAvatar(followGlobal: Boolean = false, editedBytes: ByteArray? = null,
        expectedSessionId: String? = null) = guarded {
        val session = state.value.selectedSession ?: return@guarded
        check(expectedSessionId == null || session.id == expectedSessionId) { "会话已切换，请重新选择头像" }
        mutableState.update { it.copy(error = null) }
        val bytes = if (followGlobal) null else editedBytes ?: run {
            val path = imagePicker.pickOpenFile(DesktopFileType("会话玩家头像", listOf("png", "jpg", "jpeg", "webp", "gif"))) ?: return@guarded
            withContext(Dispatchers.IO) {
                val prepared = requireNotNull(imageStore).prepare(path)
                DesktopImageEditing.png(DesktopImageEditing.decode(prepared.bytes, longestSide = 1024))
            }
        }
        val warning = requireNotNull(imageStore).replacePlayerAvatar(session.id, bytes)
        val saved = requireNotNull(chats.getSession(session.id))
        stateLock.withLock {
            if (state.value.selectedSession?.id == session.id) {
                settingsBaseline = settingsBaseline?.copy(desktopPlayerAvatar = saved.desktopPlayerAvatar)
                mutableState.update { current -> current.copy(selectedSession = saved,
                    sessionSettingsDraft = current.sessionSettingsDraft?.copy(desktopPlayerAvatar = saved.desktopPlayerAvatar),
                    globalPlayerAvatar = com.example.chatbar.domain.chat.PlayerRolePolicy.avatar(saved, current.selectedCharacter, current.defaultPlayerAvatar),
                    status = warning ?: if (followGlobal) "会话头像已恢复跟随全局" else "会话头像已保存") }
            }
        }
    }

    suspend fun setBackgroundOpacity(value: Float) = guarded {
        val saved = settings.updateAppSettings { it.copy(chatBackgroundImageOpacity = value.coerceIn(0f, 1f)) }
        mutableState.update { it.copy(backgroundOpacity = saved.chatBackgroundImageOpacity) }
    }

    suspend fun characterSummary(id: String): DesktopCharacterManagementPresentation? = characters.getById(id)?.let { card ->
        withContext(Dispatchers.IO) { desktopCharacterManagementPresentation(card) { ref -> ref?.let { runCatching { characterResources.readBytes(it) }.getOrNull() } } }
    }

    suspend fun imageModelSummary(): String {
        val app = settings.getAppSettings()
        val session = state.value.selectedSession
        val target = com.example.chatbar.domain.image.NovelAiImageModelResolution.resolve(session?.novelAiImageModel,
            state.value.selectedCharacter?.defaultNovelAiImageModel, app.novelAiImageModel)
        return "${target.displayName} · 设计模型：${models.resolveImageModel(session?.imageModelId, app)?.displayName ?: "未配置"}"
    }

    suspend fun setAutomaticImages(enabled: Boolean) = guarded {
        val session = requireNotNull(state.value.selectedSession)
        chats.saveSessionSettingsDraft(session, session.copy(automaticImageGenerationEnabled = enabled))
        settingsBaseline = settingsBaseline?.copy(automaticImageGenerationEnabled = enabled)
        mutableState.update { it.copy(selectedSession = it.selectedSession?.copy(automaticImageGenerationEnabled = enabled),
            sessionSettingsDraft = it.sessionSettingsDraft?.copy(automaticImageGenerationEnabled = enabled)) }
    }

    suspend fun setImagePromptRequirement(value: String) = guarded {
        val session = requireNotNull(state.value.selectedSession)
        chats.saveSessionSettingsDraft(session, session.copy(imagePromptPreference = value))
        settingsBaseline = settingsBaseline?.copy(imagePromptPreference = value)
        mutableState.update { it.copy(selectedSession = it.selectedSession?.copy(imagePromptPreference = value),
            sessionSettingsDraft = it.sessionSettingsDraft?.copy(imagePromptPreference = value)) }
    }

    suspend fun send(): String? = launch(continuation = false)

    suspend fun continueReply(): String? = continueReply(state.value.selectedSession?.id)

    suspend fun continueReply(expectedSessionId: String?): String? =
        expectedSessionId?.let { launch(continuation = true, expectedSessionId = it) }

    suspend fun continueEmptyComposer(expectedSessionId: String?): String? =
        expectedSessionId?.let { launch(continuation = true, expectedSessionId = it, requireEmptyComposer = true) }

    fun stop(taskId: String): Boolean = taskRuntime.requestUserStop(taskId)

    suspend fun checkMessageFormat(message: ChatMessage): String? {
        var task: String? = null
        guarded {
            require(message.role == MessageRole.ASSISTANT)
            check(!desktopRepairCommitBlocked(message, desktopRepairStateFor(message, requireNotNull(formatRepair).states.value))) {
                "提交结果未确认，请重新加载并核对消息"
            }
            task = requireNotNull(formatRepair).repair(message.sessionId, message.id)
        }
        return task
    }

    suspend fun restoreMessageFormat(message: ChatMessage): String? {
        var task: String? = null
        guarded {
            check(desktopCanRestoreFormat(message)) { "当前候选没有可用的原文恢复点" }
            check(!desktopRepairCommitBlocked(message, desktopRepairStateFor(message, requireNotNull(formatRepair).states.value))) {
                "提交结果未确认，请重新加载并核对消息"
            }
            task = requireNotNull(formatRepair).restore(message.sessionId, message.id)
        }
        return task
    }

    suspend fun verifyMessageFormatCommit(message: ChatMessage): Boolean {
        var confirmed = false
        guarded {
            confirmed = requireNotNull(formatRepair).confirmCommitReload(message)
            refreshAfterTerminalTask(message.sessionId)
        }
        return confirmed
    }

    suspend fun redoMessageFormat(message: ChatMessage): String? {
        var task: String? = null
        guarded {
            check(desktopCanRedoFormat(message)) { "当前备选没有可用的修复结果" }
            check(!desktopRepairCommitBlocked(message, desktopRepairStateFor(message, requireNotNull(formatRepair).states.value))) {
                "提交结果未确认，请重新加载并核对消息"
            }
            task = requireNotNull(formatRepair).redo(message.sessionId, message.id)
        }
        return task
    }

    fun stopMessageFormat(message: ChatMessage,
        taskId: String? = taskRuntime.runningRepair(message.sessionId, message.id)?.taskId): Boolean {
        val active = taskRuntime.runningRepair(message.sessionId, message.id) ?: return false
        return active.taskId == taskId && taskRuntime.requestUserStop(active.taskId)
    }

    suspend fun regenerate(messageId: String): String? {
        var taskId: String? = null
        guarded {
            val session = state.value.selectedSession ?: return@guarded
            taskId = if (voices == null) taskRuntime.launchRegeneration(session.id, messageId)
            else voices.mutateMessage(session.id, messageId) { taskRuntime.launchRegeneration(session.id, messageId) }
        }
        return taskId
    }

    suspend fun selectAssistantAlternative(messageId: String, direction: Int) = guarded {
        val session = state.value.selectedSession ?: return@guarded
        withNormalMessageMutation(session.id, messageId) {
            val message = chats.getMessage(messageId, session.id) ?: return@withNormalMessageMutation
            if (message.role != MessageRole.ASSISTANT || message.alternatives.size <= 1) return@withNormalMessageMutation
            val size = settings.getAppSettings().defaultContextWindowSize.coerceAtLeast(0)
            if (messageId !in eligibleAlternativeIds(session.id, size)) return@withNormalMessageMutation
            val next = (message.currentAlternativeIndex + direction).coerceIn(0, message.alternatives.lastIndex)
            if (next == message.currentAlternativeIndex) return@withNormalMessageMutation
            chats.updateMessage(MessageAlternativeVersionPolicy.select(message, next))
        }
        refreshAfterTerminalTask(session.id)
    }

    suspend fun pickMessageEditImage(): DesktopPendingImage? {
        var prepared: DesktopPendingImage? = null
        guarded {
            val path = imagePicker.pickOpenFile(DesktopFileType("图片", listOf("png", "apng", "jpg", "jpeg", "webp", "gif"))) ?: return@guarded
            prepared = withContext(Dispatchers.IO) { requireNotNull(imageStore).prepare(path) }
        }
        return prepared
    }

    suspend fun editMessage(messageId: String, content: String, retainedImages: List<String>? = null,
        additions: List<DesktopPendingImage> = emptyList(), expected: ChatMessage? = null): Boolean {
        var saved = false
        guarded {
            val session = state.value.selectedSession ?: return@guarded
            check(!hasActiveTask(session.id)) { "Message editing is unavailable during generation" }
            withMessageMutation(session.id, messageId) {
                val message = chats.getMessage(messageId, session.id) ?: error("Message no longer exists")
                check(expected == null || message == expected) { "Message changed; reopen editing" }
                val retained = retainedImages ?: message.images
                require(content.isNotBlank() || retained.isNotEmpty() || additions.isNotEmpty()) { "Message cannot be empty" }
                val warning = if (retainedImages != null || additions.isNotEmpty()) requireNotNull(imageStore).editMessage(message, content, retained, additions)
                else { chats.updateMessage(
                    MessageAlternativeVersionPolicy.editCurrentContent(message, content)
                        .copy(formatRepairNotice = null),
                ); null }
                refreshAfterTerminalTask(session.id)
                if (warning != null) mutableState.update { it.copy(status = warning) }
                saved = true
            }
        }
        return saved
    }

    suspend fun deleteMessageImage(original: ChatMessage, reference: String): Boolean {
        var deleted = false
        guarded {
            check(!hasActiveTask(original.sessionId)) { "Image deletion is unavailable during generation" }
            withMessageMutation(original.sessionId, original.id) {
                val warning = requireNotNull(imageStore).deleteImage(original, reference)
                refreshAfterTerminalTask(original.sessionId)
                if (warning != null) mutableState.update { it.copy(status = warning) }
                deleted = true
            }
        }
        return deleted
    }

    suspend fun editMessageSegment(messageId: String, start: Int, endExclusive: Int,
        replacement: String, expectedContent: String? = null, expected: ChatMessage? = null): Boolean {
        var saved = false
        guarded {
            val session = state.value.selectedSession ?: return@guarded
            check(!hasActiveTask(session.id)) { "Message editing is unavailable during generation" }
            val message = expected ?: chats.getMessage(messageId, session.id) ?: error("Message no longer exists")
            check(message.id == messageId && message.sessionId == session.id) { "消息已变化，请重新打开分段操作" }
            require(message.role == MessageRole.ASSISTANT) { "Only Assistant segments can be edited" }
            check(expectedContent == null || message.displayContent == expectedContent) { "Message changed; reopen segment actions" }
            require(parseRoleplayTextSegments(message.displayContent).any {
                it.start == start && it.endExclusive == endExclusive
            }) { "Message segment changed; reopen segment actions" }
            val updated = editRoleplayMessageSegment(message, start, endExclusive, replacement).message?.copy(formatRepairNotice = null)
            val warning = withMessageMutation(session.id, messageId, retryAlternativeAdmission = replacement.isBlank()) {
                commitAlternativeChange(message, updated, "消息已变化，请重新打开分段操作")
            }
            saved = true
            refreshAfterTerminalTask(session.id)
            if (warning != null) mutableState.update { it.copy(status = warning) }
        }
        return saved
    }

    suspend fun deleteAssistantAlternative(expected: ChatMessage, versionId: String): Boolean {
        var deleted = false
        guarded {
            val session = state.value.selectedSession ?: return@guarded
            check(session.id == expected.sessionId && expected.role == MessageRole.ASSISTANT) { "回复不属于当前会话" }
            check(!hasActiveTask(session.id)) { "生成期间不能删除备选" }
            val replacement = MessageAlternativeVersionPolicy.remove(expected, versionId)
            val warning = withMessageMutation(session.id, expected.id, retryAlternativeAdmission = true) {
                commitAlternativeChange(expected, replacement, "消息已变化，请重新确认删除")
            }
            deleted = true
            refreshAfterTerminalTask(session.id)
            if (warning != null) mutableState.update { it.copy(status = warning) }
        }
        return deleted
    }

    suspend fun deleteMessage(messageId: String, expected: ChatMessage? = null): Boolean {
        var deleted = false
        guarded {
            val session = state.value.selectedSession ?: return@guarded
            check(!hasActiveTask(session.id)) { "Message deletion is unavailable during generation" }
            val source = expected ?: chats.getMessage(messageId, session.id) ?: error("消息已不存在")
            check(source.id == messageId && source.sessionId == session.id) { "消息已变化，请重新确认删除" }
            val assistant = source.role == MessageRole.ASSISTANT
            val warning = withMessageMutation(session.id, messageId, retryAlternativeAdmission = assistant) {
                if (assistant) commitAlternativeChange(source, null, "消息已变化，请重新确认删除")
                else deleteOwnedMessage(session.id, messageId, source)
            }
            deleted = true
            refreshAfterTerminalTask(session.id)
            if (warning != null) mutableState.update { it.copy(status = warning) }
        }
        return deleted
    }

    private suspend fun commitAlternativeChange(previous: ChatMessage, replacement: ChatMessage?, staleMessage: String): String? {
        if (replacement == null) {
            if (alternativeRemoval == null) return deleteOwnedMessage(previous.sessionId, previous.id, previous)
            currentCoroutineContext().ensureActive()
            return withContext(NonCancellable) { alternativeRemoval.invoke(previous, null, staleMessage) }
        }
        val retained = MessageAlternativeVersionPolicy.versions(replacement).map { it.id }.toSet()
        val removesVersion = MessageAlternativeVersionPolicy.versions(previous).any { it.id !in retained }
        val commit: suspend () -> String? = commit@{
            var attempted: ChatMessage? = null
            var writeFailure: Exception? = null
            val saved = try {
                checkNotNull(chats.updateMessageIfUnchangedReturningSnapshot(previous, replacement) { attempted = it }) { staleMessage }
            } catch (failure: Exception) {
                val proposed = attempted ?: throw failure
                val observed = chats.readMessageDurable(previous.id, previous.sessionId)
                if (observed !is com.example.chatbar.data.local.JsonFileStorage.EntityReadResult.Valid || observed.value != proposed) throw failure
                writeFailure = failure
                proposed
            }
            voices?.removeDeletedAlternatives(previous, saved)
            if (writeFailure != null) {
                try { chats.reconcileCommittedMessage(saved) }
                catch (failure: Exception) {
                    // The source is already committed and voice cleanup finished. Refresh that fact,
                    // retain a visible warning and let the normal mutation owner notify memory.
                    return@commit "正文已保存，已清理明确归属录音；会话摘要仍待重新核对"
                }
                "正文已保存；首次写入的派生信息发生错误，现已重新核对并完成录音清理"
            } else null
        }
        return if (removesVersion) {
            // Cancellation before admission keeps the source intact. Once source publication starts,
            // its exact receipt and version cleanup finish together under the existing mutation owner.
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                if (alternativeRemoval == null) commit() else alternativeRemoval.invoke(previous, replacement, staleMessage)
            }
        } else commit()
    }

    private suspend fun deleteOwnedMessage(sessionId: String, messageId: String, expected: ChatMessage? = null): String? {
        val message = chats.getMessage(messageId, sessionId) ?: error("Message no longer exists")
        check(expected == null || (expected.id == messageId && expected.sessionId == sessionId && expected == message)) {
            "消息已变化，请重新确认删除"
        }
        check(chats.deleteMessageIfUnchanged(expected ?: message)) { "消息已变化，请重新确认删除" }
        voices?.removeDeletedMessage(sessionId, messageId)
        return imageStore?.cleanupRemoved(message.images)
    }

    suspend fun relinkArchivedSession(characterId: String): Boolean {
        var relinked = false
        guarded {
            val session = state.value.selectedSession ?: return@guarded
            chats.relinkArchivedSession(session.id, characterId, characters)
            stateLock.withLock {
                val characterItems = characters.getAll().map { DesktopPrimaryChoice(it.id, it.name) }
                val sessions = sessionItems(characterItems, state.value.sessionQuery)
                loadSelection(session.id, characterItems, sessions, preserveWindow = true)
                val saved = state.value.selectedSession ?: error("Session no longer exists")
                settingsBaseline = saved
                mutableState.update { current ->
                    current.copy(sessionSettingsDraft = if (current.sessionSettingsDirty) {
                        current.sessionSettingsDraft?.copy(characterCardId = characterId)
                    } else saved)
                }
            }
            relinked = true
        }
        return relinked
    }

    private suspend fun launch(continuation: Boolean, expectedSessionId: String? = null,
        requireEmptyComposer: Boolean = false): String? {
        var accepted: String? = null
        guarded {
            draftLock.withLock {
                val (current, revision) = synchronized(composerLock) {
                    val snapshot = state.value
                    snapshot to snapshot.selectedSession?.id?.let(draftPersistence::latestRevision)
                }
                val session = current.selectedSession ?: return@withLock
                if (expectedSessionId != null && session.id != expectedSessionId) return@withLock
                if (requireEmptyComposer && (current.composerDraft.isNotBlank() || current.pendingImages.isNotEmpty())) {
                    mutableState.update { it.copy(error = "草稿或附件已变化，请重新发送") }
                    return@withLock
                }
                if (current.selectedCharacterMissing || characters.getById(session.characterCardId) == null) {
                    mutableState.update {
                        it.copy(selectedCharacterMissing = true, error = "Archived session: character is missing")
                    }
                    return@withLock
                }
                val modelStatus = models.status(session.modelId, settings.getAppSettings())
                if (!modelStatus.isUsable) {
                    mutableState.update {
                        it.copy(
                            modelUsable = false,
                            configurationMessage = modelStatus.errors.firstOrNull(),
                            error = modelStatus.errors.firstOrNull() ?: "No usable chat model",
                        )
                    }
                    return@withLock
                }
                val text = if (continuation) "" else current.composerDraft
                val attachments = if (continuation) emptyList() else current.pendingImages
                if (!continuation && text.isBlank() && attachments.isEmpty()) return@withLock
                try {
                    accepted = taskRuntime.launchChat(session.id, text, attachments)
                    if (!continuation) {
                        pendingBySession.remove(session.id)
                        mutableState.update { it.copy(pendingImages = emptyList()) }
                    }
                } catch (rejected: DesktopTaskAdmissionException) {
                    mutableState.update { it.copy(error = rejected.message) }
                    return@withLock
                }
                if (!continuation) {
                    val clear = synchronized(composerLock) {
                        draftPersistence.clearIfCurrent(session.id, revision)?.also {
                            pendingComposerClear = it
                        }
                    }
                    // Cancelling this waiter cannot cancel the write or its UI-state completion callback.
                    draftPersistence.await(clear)
                }
            }
        }
        return accepted
    }

    private fun onDraftResult(revision: DesktopDraftRevision, successful: Boolean) {
        synchronized(composerLock) {
            if (!successful) {
                mutableState.update { it.copy(error = "Unable to save chat draft") }
            } else if (pendingComposerClear == revision &&
                draftPersistence.latestRevision(revision.sessionId) == revision
            ) {
                pendingComposerClear = null
                mutableState.update {
                    if (it.selectedSession?.id == revision.sessionId) it.copy(composerDraft = "", error = null) else it
                }
            }
        }
    }

    private suspend fun sessionItems(characterItems: List<DesktopPrimaryChoice>, query: String): List<DesktopPrimarySessionItem> {
        val names = characterItems.associate { it.id to it.label }
        val found = if (query.isBlank()) chats.getAllSessions() else sessionSearch(query.trim())
        if (found.isEmpty()) return emptyList()
        val cards = characters.getAll().associateBy(CharacterCard::id)
        val globalPlayerName = settings.getPlayerSetting().playerName
        return found.map { session ->
            DesktopPrimarySessionItem(
                id = session.id,
                title = desktopRenderedSessionTitle(session, cards[session.characterCardId], globalPlayerName)
                    .takeIf(String::isNotBlank) ?: session.id,
                displayTitleOverride = session.displayTitleOverride,
                pinned = session.isPinned,
                characterName = names[session.characterCardId],
                avatarReference = cards[session.characterCardId]?.avatar,
                lastMessagePreview = desktopRenderSessionText(
                    session, session.lastMessagePreview ?: "开始全新对话…",
                    cards[session.characterCardId], globalPlayerName,
                ),
            )
        }
    }

    private suspend fun loadSelection(
        id: String,
        characterItems: List<DesktopPrimaryChoice>,
        sessions: List<DesktopPrimarySessionItem>,
        preserveWindow: Boolean,
        searchNavigation: DesktopChatSearchNavigation? = null,
    ): Boolean {
        if (searchNavigation == null) memory?.selectSession(id)
        selection@ while (true) {
            if (searchNavigation?.isCurrent?.invoke() == false) return false
            val session = chats.getSession(id) ?: error("Session no longer exists")
            val initial = synchronized(readingLock) { state.value }
            val sameSession = initial.selectedSession?.id == id
            val position = if (!sameSession) readingPositions.load(id) else initial.readingPosition
            val restorePosition = if (sameSession) initial.viewportRestorePosition else
                listOfNotNull(position, readingPositions.latestPosition(id)).maxByOrNull { it.capturedAt }
            val proposed = searchNavigation?.hit?.messageId ?: if (sameSession) initial.messageWindowAnchorId else restorePosition?.anchorMessageId
            val anchor = validWindowAnchor(id, proposed, initial.takeIf { sameSession })
            val page = chats.getInitialMessagePage(id, anchor)
            afterWindowRead()
            val appSettings = settings.getAppSettings()
            val alternativeEligibleIds = eligibleAlternativeIds(
                id, appSettings.defaultContextWindowSize.coerceAtLeast(0),
            )
            val playerSetting = settings.getPlayerSetting()
            val selectedCharacter = characters.getById(session.characterCardId)
            val people = if (selectedCharacter?.characters.isNullOrEmpty()) emptyList() else {
                val timeline = chats.getMessagesReadOnly(id)
                withContext(Dispatchers.Default) { desktopChatPeople(selectedCharacter, timeline, session) }
            }
            val modelConfiguration = models.configuration(appSettings)
            val modelStatus = modelConfiguration.status(session.modelId)
            val effective = modelConfiguration.chatModel(session.modelId)
            val diagnostic = desktopModelDiagnostic(
                session.modelId, effective, appSettings,
                effective?.id?.let { modelRepository?.getModel(it) }, catalogProvider(effective?.sourcePresetKey),
            )
            val modelChoices = modelConfiguration.chatModels
                .map { DesktopPrimaryChoice(it.id, it.desktopAccountLabel()) }
            val effectiveModels = desktopEffectiveModels(modelConfiguration)
            val formatChoices = formats.getAll().map { DesktopPrimaryChoice(it.id, it.name) }
            val worldBookChoices = worldBooks.getAll().map { DesktopPrimaryChoice(it.id, it.name) }
            val persistedDraft = if (state.value.selectedSession?.id == id) null else {
                draftPersistence.flush(id)
                chats.getSessionDraft(id)
            }
            val deferredSelection: suspend () -> Unit = { selectSession(id) }
            // Edits may arrive while selection reads suspend. Commit a switch only after the outgoing
            // revision is durable, checking it again under the same lock used to capture edits.
            while (true) {
                val outgoing = synchronized(composerLock) {
                    state.value.selectedSession?.id?.takeIf { it != id }?.let(draftPersistence::latestRevision)
                }
                draftPersistence.await(outgoing)
                var obsoleteWindow = false
                var deferred = false
                var rejected = false
                val publish = publish@ { synchronized(composerLock) { synchronized(readingLock) { synchronized(sessionSettingsLock) {
                    val current = state.value
                    // Reads may suspend while the user edits. Never publish the earlier draft snapshot,
                    // nor switch away from edits that arrived after navigation was requested.
                    if (searchNavigation != null && (!searchNavigation.isCurrent() || current.sessionSettingsSaving ||
                        (current.selectedSession?.id != id && (current.sessionSettingsDirty || searchHasMemoryEditor())))) {
                        rejected = true
                        return@publish false
                    }
                    if (current.selectedSession?.id != id && current.sessionSettingsDirty) {
                        pendingSessionSettingsLeave = deferredSelection
                        mutableState.update { it.copy(sessionSettingsLeavePrompt = true) }
                        deferred = true
                        return@publish false
                    }
                    val latest = current.selectedSession?.id?.takeIf { it != id }?.let(draftPersistence::latestRevision)
                    obsoleteWindow = if (sameSession) current.messageWindowRevision != initial.messageWindowRevision
                        else (readingPositions.latestPosition(id)?.capturedAt ?: Long.MIN_VALUE) > (restorePosition?.capturedAt ?: Long.MIN_VALUE)
                    if (latest != outgoing || obsoleteWindow) false else {
                        val keepDraft = current.selectedSession?.id == id && (preserveWindow ||
                            current.sessionSettingsDirty || current.sessionSettingsDraft != settingsBaseline ||
                            current.sessionReplyLengthInput != settingsBaseline?.replyLength?.toString())
                        if (current.selectedSession?.id != id) pendingSessionSettingsLeave = null
                        if (!keepDraft) settingsBaseline = session
                        mutableState.value = current.copy(
                            characters = characterItems,
                            sessions = sessions,
                            selectedSession = session,
                            selectedCharacter = selectedCharacter,
                            selectedCharacterMissing = selectedCharacter == null,
                            messages = page.messages,
                            people = people,
                            hasOlderMessages = page.hasOlder,
                            hasNewerMessages = page.hasNewer,
                            readingPosition = if (sameSession) current.readingPosition else position,
                            viewportRestorePosition = if (sameSession) current.viewportRestorePosition else restorePosition,
                            messageRevealRequest = if (sameSession) current.messageRevealRequest else null,
                            readingPositionError = if (sameSession) current.readingPositionError else readingPositions.hasError(id),
                            messageWindowAnchorId = anchor?.takeIf { a -> page.messages.any { it.id == a } }
                                ?: page.messages.lastOrNull()?.id,
                            messageWindowRevision = current.messageWindowRevision + 1,
                            totalMessageCount = page.totalMessageCount,
                            pendingImages = pendingBySession[id].orEmpty(),
                            backgroundOpacity = appSettings.chatBackgroundImageOpacity,
                            composerDraft = if (current.selectedSession?.id == id) current.composerDraft else persistedDraft.orEmpty(),
                            modelUsable = modelStatus.isUsable,
                            modelDiagnostic = diagnostic,
                            configurationMessage = modelStatus.errors.firstOrNull(),
                            sessionSettingsDraft = if (keepDraft) current.sessionSettingsDraft else session,
                            sessionReplyLengthInput = if (keepDraft) current.sessionReplyLengthInput else session.replyLength.toString(),
                            sessionSettingsDirty = keepDraft && current.sessionSettingsDirty,
                            sessionSettingsLeavePrompt = current.selectedSession?.id == id && current.sessionSettingsLeavePrompt,
                            modelChoices = modelChoices,
                            effectiveModels = effectiveModels,
                            formatChoices = formatChoices,
                            worldBookChoices = worldBookChoices,
                            globalPlayerName = com.example.chatbar.domain.chat.PlayerRolePolicy.name(session, selectedCharacter, playerSetting.playerName),
                            globalPlayerAvatar = com.example.chatbar.domain.chat.PlayerRolePolicy.avatar(session, selectedCharacter, playerSetting.desktopAvatar),
                            defaultPlayerAvatar = playerSetting.desktopAvatar,
                            assistantSegmentedBubblesEnabled = appSettings.assistantSegmentedBubblesEnabled,
                            narrativeModesEnabled = !appSettings.disableNarrativeModes,
                            chatBubbleFontScale = desktopSafeBubbleFontScale(appSettings.chatBubbleFontScale),
                            alternativeEligibleIds = alternativeEligibleIds,
                            error = null,
                        )
                        if (searchNavigation != null) {
                            memory?.selectSession(id)
                            searchNavigation.hit?.let { applyMessageWindow(page, it.messageId, preserveViewport = false, reveal = true) }
                        }
                        true
                    }
                } } } }
                val bodyHit = searchNavigation?.hit
                val selected = when {
                    searchNavigation == null -> publish()
                    bodyHit != null -> chats.withLockedMessageSnapshot(id, bodyHit.messageId) { durable ->
                        val loaded = page.messages.singleOrNull { it.id == bodyHit.messageId }
                        if (!searchNavigation.isCurrent() || loaded == null ||
                            !DesktopChatBodySearch.matches(durable, bodyHit, searchNavigation.query) ||
                            !DesktopChatBodySearch.matches(loaded, bodyHit, searchNavigation.query)) {
                            rejected = true
                            false
                        } else searchNavigation.publishIfCurrent(publish)
                    }
                    else -> {
                        if (searchNavigation.validateSessionText?.invoke() != true) {
                            rejected = true
                            false
                        } else searchNavigation.publishIfCurrent(publish)
                    }
                }
                if (deferred || rejected || searchNavigation?.isCurrent?.invoke() == false) return false
                if (obsoleteWindow) continue@selection
                if (selected) return true
            }
        }
    }

    /** A missing live anchor uses its current-window neighbour, not the repository's latest-page fallback. */
    private suspend fun validWindowAnchor(id: String, anchor: String?, current: DesktopPrimaryChatState?): String? {
        if (anchor == null || chats.getMessage(anchor, id) != null) return anchor
        val messages = current?.messages.orEmpty()
        val at = messages.indexOfFirst { it.id == anchor }.takeIf { it >= 0 }
            ?: current?.readingPosition?.fallbackMessageIndex?.coerceIn(0, messages.lastIndex.coerceAtLeast(0)) ?: 0
        val candidates = messages.drop(at) + messages.take(at).asReversed()
        return candidates.firstOrNull { chats.getMessage(it.id, id) != null }?.id
    }

    fun hasActiveTask(sessionId: String): Boolean = taskRuntime.hasActiveSessionTask(sessionId)

    private suspend fun eligibleAlternativeIds(sessionId: String, contextSize: Int): Set<String> {
        val candidates = chats.getContextCandidateMessagesReadOnly(sessionId, contextSize + 4)
        return ContextWindowManager().getRecentMessages(candidates, contextSize)
            .filter { it.role == MessageRole.ASSISTANT && it.alternatives.size > 1 }
            .mapTo(mutableSetOf(), ChatMessage::id)
    }

    private suspend inline fun guarded(crossinline action: suspend () -> Unit) {
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            mutableState.update { it.copy(error = failure.message ?: failure::class.simpleName) }
        }
    }
}

/** Match the official session save boundary while preserving text during editing. */
private fun ChatSession.withNormalizedVoiceLanguage(): ChatSession =
    copy(voiceLanguage = voiceLanguage?.trim()?.takeIf(String::isNotEmpty))
