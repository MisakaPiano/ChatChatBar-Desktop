package com.example.chatbar.desktop

import com.example.chatbar.domain.voice.*
import com.example.chatbar.desktop.security.DesktopCredentialCall
import com.example.chatbar.data.operation.AppDataOperationGate
import com.example.chatbar.data.operation.NoOpAppDataOperationGate

import com.example.chatbar.data.local.entity.CharacterCard
import com.example.chatbar.data.local.entity.CharacterInfo
import com.example.chatbar.data.local.entity.ChatMessage
import com.example.chatbar.data.local.entity.ChatSession
import com.example.chatbar.data.local.entity.GeneratedVoiceMessage
import com.example.chatbar.data.local.entity.MessageRole
import com.example.chatbar.data.repository.CharacterRepository
import com.example.chatbar.data.repository.ChatRepository
import com.example.chatbar.data.repository.SettingsRepository
import com.example.chatbar.data.repository.VoiceMessageRepository
import com.example.chatbar.domain.chat.MessageAlternativeVersionPolicy
import com.example.chatbar.domain.model.EffectiveModelResolver
import com.example.chatbar.domain.model.hasConfiguredAuthentication
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

internal data class DesktopVoiceFeedback(val sessionId: String, val messageId: String, val voiceId: String, val batchId: String, val text: String)

enum class VoiceGenerationPhase {
    QUEUED,
    TRANSLATING,
    TAGGING,
    AWAITING_TEXT_CONFIRMATION,
    SYNTHESIZING,
    FAILED,
    CANCELLED
}

data class VoiceTextConfirmationState(
    val targetId: String,
    val characterName: String,
    val originalText: String,
    val proposedTaggedText: String
)

data class VoiceGenerationBatchState(
    val id: String,
    val sessionId: String,
    val messageId: String,
    val phase: VoiceGenerationPhase,
    val totalCount: Int = 0,
    val completedCount: Int = 0,
    val receivedBytes: Long = 0L,
    val modelStreamText: String = "",
    val retryNotice: String? = null,
    val rejectedRetryCount: Int = 0,
    val translationRequested: Boolean = false,
    val taggingSkipped: Boolean = false,
    val textConfirmations: List<VoiceTextConfirmationState> = emptyList(),
    val errors: Map<String, String> = emptyMap(),
    val createdAt: Long = System.currentTimeMillis()
)

private data class VoiceGenerationTarget(
    val message: ChatMessage,
    val segment: CurrentVoiceSegment,
    val targetId: String,
    val anchorId: String?,
    val sourceOrder: Long,
    val character: CharacterInfo,
    val sourceKind: String
)

private data class TargetGenerationResult(
    val target: VoiceGenerationTarget,
    val voice: GeneratedVoiceMessage? = null,
    val error: String? = null
)

private data class PendingAutoPlay(
    val batchId: String,
    val sessionId: String,
    val messageOrder: Long,
    val foregroundGeneration: Long,
    val createdAt: Long,
    val terminal: Boolean = false,
    val voices: List<GeneratedVoiceMessage>? = null
)

internal class DesktopFishGenerationCoordinator(
    private val scope: CoroutineScope,
    private val chatRepository: ChatRepository,
    private val characterRepository: CharacterRepository,
    private val settingsRepository: SettingsRepository,
    private val voiceRepository: VoiceMessageRepository,
    private val credentials: DesktopFishAudioCredentials,
    private val fishAudioService: DesktopFishVoiceTransport,
    private val tagService: FishAudioTagService,
    private val modelResolver: EffectiveModelResolver,
    private val storage: DesktopVoiceAudioStore,
    private val playback: DesktopVoicePlayback,
    private val operationGate: AppDataOperationGate = NoOpAppDataOperationGate,
) {
    private val admission = Any()
    private var accepting = true
    private fun registerJob(id: String, job: Job) = synchronized(admission) {
        if (!accepting) { job.cancel(); error("语音协调器正在关闭") }
        jobs[id] = job
        stageJobs[job] = id
        job.invokeOnCompletion { error ->
            stageJobs.remove(job)
            // Also covers cancellation before a lazy body's first dispatch. Duplicate retirement
            // is scoped to this exact stage; confirmation can already own a replacement Job.
            if (error != null) scope.launch {
                try { retireVoiceStage(id, job, error) } finally { jobs.remove(id, job) }
            } else jobs.remove(id, job)
        }
        job.start()
    }
    private suspend fun retireVoiceStage(batchId: String, owner: Job, failure: Throwable) {
        val current = synchronized(admission) {
            if (jobs[batchId] !== owner) false else {
                pendingTextConfirmations.remove(batchId)
                if (failure is CancellationException) markCancelled(batchId) else failBatch(batchId, failure)
                true
            }
        }
        if (current) finishAutoPlay(batchId, null, owner)
    }
    private fun launchVoiceJob(
        batchId: String,
        predecessor: Job? = null,
        frozenCredential: DesktopCredentialCall? = null,
        block: suspend () -> Unit,
    ): Job {
        val credential = runCatching { frozenCredential ?: credentials.captureCall() }
        lateinit var owner: Job
        owner = scope.launch(start = CoroutineStart.LAZY) {
            try {
                // Only consecutive stages of this same confirmed batch wait for each other.
                predecessor?.join()
                operationGate.withNormalOperation { withContext(credential.getOrThrow()) {
                    block()
                } }
            } catch (failure: Throwable) {
                withContext(NonCancellable) {
                    if (failure is CancellationException) predecessor?.cancelAndJoin()
                    retireVoiceStage(batchId, owner, failure)
                }
                if (failure is CancellationException) throw failure
            }
        }
        return owner
    }
    private fun strictFishModel(model: String, authorizedModel: String? = null): String {
        check(authorizedModel == null || model == authorizedModel) { "Fish 模型已变化；请重新打开并确认语音操作" }
        return DesktopFishModelPolicy.synthesis(model)
    }
    private suspend fun <T> networkWork(batchId: String, sessionId: String, cardId: String, messageId: String,
        block: suspend () -> T): T = withContext(DesktopUsageParent(DesktopUsageContext(
            DesktopUsageSource.CHAT, taskId = batchId, sessionId = sessionId, cardId = cardId, subjectId = messageId))) { block() }
    suspend fun closeAndDrain() = withContext(NonCancellable) {
        val pending = synchronized(admission) { accepting = false; stageJobs.keys.toList().onEach { it.cancel() } }
        pending.joinAll(); pendingTextConfirmations.clear(); clearAutoPlay(); playback.stop()
    }

    private fun sourceVersion(expected: ChatMessage, current: ChatMessage, versionId: String?) = run {
        check(current.id == expected.id && current.sessionId == expected.sessionId && current.role == expected.role)
        val captured = if (versionId == null) MessageAlternativeVersionPolicy.activeVersion(expected)
            else MessageAlternativeVersionPolicy.versions(expected).singleOrNull { it.id == versionId }
                ?: error("语音来源版本已不存在")
        val retained = MessageAlternativeVersionPolicy.versions(current).singleOrNull { it.id == captured.id }
            ?: error("语音来源版本已不存在")
        check(retained.content == captured.content) { "语音来源正文已变化" }
        check(retained.narrativeMode == captured.narrativeMode) { "语音来源叙事模式已变化" }
        check(retained.actionOptionsFormat == captured.actionOptionsFormat) { "语音来源行动选项格式已变化" }
        retained
    }

    private suspend fun persistPublishedVoice(voice: GeneratedVoiceMessage, expected: ChatMessage) =
        chatRepository.withLockedMessageSnapshot(voice.sessionId, voice.messageId) { current ->
        val version = sourceVersion(expected, current, voice.messageVersionId)
        voice.anchorId?.let { anchor ->
            check(voiceRepository.ensureAnchorsForVersion(current, version.id, version.content)
                .any { it.anchor.id == anchor }) { "语音来源片段已变化" }
        }
        try { voiceRepository.save(voice) }
        catch (error: Exception) {
            // A post-write failure is not proof of no commit. Confirm exact durable bytes before
            // admitting success; unknown/different records preserve audio and fail visibly.
            val observed = voiceRepository.readDurable(voice.id)
            if (observed is com.example.chatbar.data.local.JsonFileStorage.EntityReadResult.Valid && observed.value == voice) {
                voiceRepository.reload()
            } else throw error
        }
    }

    private suspend fun releaseArtifact(path: String): Boolean = withContext(NonCancellable) {
        if (voiceRepository.isAudioReferenced(path)) false else storage.deleteIfOwned(path)
    }

    private val ttsSlots = Semaphore(5)
    private val jobs = ConcurrentHashMap<String, Job>()
    private val stageJobs = ConcurrentHashMap<Job, String>()
    private val pendingTextConfirmations =
        ConcurrentHashMap<String, PendingVoiceTextConfirmation>()
    private val autoPlayMutex = Mutex()
    private val pendingAutoPlay = linkedMapOf<String, PendingAutoPlay>()
    @Volatile
    private var foregroundSessionId: String? = null
    private val foregroundGeneration = AtomicLong(0L)

    private val _batches = MutableStateFlow<List<VoiceGenerationBatchState>>(emptyList())
    val batches: StateFlow<List<VoiceGenerationBatchState>> = _batches.asStateFlow()

    private data class PendingVoiceTextConfirmation(
        val credential: DesktopCredentialCall,
        val context: GenerationContext,
        val targets: List<VoiceGenerationTarget>,
        val fishModelId: String,
        val synthesisTextById: Map<String, String>,
        val tagResult: VoiceTagBatchResult,
        val playAllMessageVoices: Boolean
    )

    fun foregroundToken(): Long = foregroundGeneration.get()

    fun setForegroundSession(sessionId: String?) {
        foregroundSessionId = sessionId
        val activeGeneration = foregroundGeneration.incrementAndGet()
        scope.launch {
            autoPlayMutex.withLock {
                pendingAutoPlay.entries.removeAll {
                    it.value.foregroundGeneration != activeGeneration
                }
            }
        }
    }

    fun generateSingle(
        sessionId: String,
        messageId: String,
        segmentIndex: Int,
        narratorCharacterId: String? = null,
        originGeneration: Long = foregroundGeneration.get(),
        authorizedFishModelId: String? = null,
    ): String = launchBatch(sessionId, messageId, originGeneration) { batchId, screenGeneration ->
        val context = loadContext(sessionId, messageId)
        val target = resolveTargets(context, narratorCharacterId)
            .firstOrNull { it.segment.segmentIndex == segmentIndex }
            ?: error("该段没有可唯一匹配的角色音色")
        registerAutoPlay(batchId, context, screenGeneration)
        runGeneration(
            batchId = batchId,
            context = context,
            targets = listOf(target),
            playAllMessageVoices = false,
            authorizedFishModelId = authorizedFishModelId
        )
    }

    fun generateWhole(
        sessionId: String,
        messageId: String,
        narratorCharacterId: String? = null,
        originGeneration: Long = foregroundGeneration.get(),
        authorizedFishModelId: String? = null,
    ): String = launchBatch(sessionId, messageId, originGeneration) { batchId, screenGeneration ->
        val context = loadContext(sessionId, messageId)
        registerAutoPlay(batchId, context, screenGeneration)
        val existing = voiceRepository.listForCurrentVersion(context.message)
        val voicedAnchors = existing.mapNotNull(GeneratedVoiceMessage::anchorId).toSet()
        val targets = resolveTargets(context, narratorCharacterId)
            .filterNot { target ->
                target.anchorId?.let(voicedAnchors::contains) == true ||
                    (target.segment.sourceScope == VoiceSourceScope.WHOLE_MESSAGE &&
                        existing.any { voice ->
                            voice.anchorId == null &&
                                voice.sourceSegmentKind == VoiceGenerationPolicy.WHOLE_MESSAGE_SOURCE_KIND &&
                                normalizeVoiceText(voice.sourceText) ==
                                normalizeVoiceText(target.segment.spokenText)
                        })
            }
        if (targets.isEmpty()) {
            finishSuccessfulBatch(
                batchId = batchId,
                context = context,
                playAllMessageVoices = true
            )
            return@launchBatch
        }
        runGeneration(
            batchId = batchId,
            context = context,
            targets = targets,
            playAllMessageVoices = true,
            authorizedFishModelId = authorizedFishModelId
        )
    }

    fun regenerate(voiceId: String, editedTaggedText: String, originGeneration: Long = foregroundGeneration.get(),
        authorizedFishModelId: String? = null): String {
        mutableFeedback.value = null
        val batchId = UUID.randomUUID().toString()
        val screenGeneration = originGeneration
        setBatch(
            VoiceGenerationBatchState(
                id = batchId,
                sessionId = "",
                messageId = "",
                phase = VoiceGenerationPhase.QUEUED,
                totalCount = 1
            )
        )
        val job = launchVoiceJob(batchId) {
                val existing = voiceRepository.get(voiceId) ?: error("语音消息不存在")
                updateBatch(batchId) {
                    it.copy(sessionId = existing.sessionId, messageId = existing.messageId)
                }
                val context = loadContext(existing.sessionId, existing.messageId)
                sourceVersion(context.message, context.message, existing.messageVersionId)
                val currentCharacter = VoiceGenerationPolicy.resolveRegenerationCharacter(
                    card = context.card,
                    characterId = existing.characterId
                ) ?: error("当前角色已不存在或未绑定 Fish Audio 音色")
                val currentBinding = checkNotNull(currentCharacter.fishAudioVoice)
                val settings = settingsRepository.getAppSettings()
                val fishModelId = strictFishModel(settings.fishAudioTtsModelId, authorizedFishModelId)
                registerAutoPlay(
                    batchId = batchId,
                    sessionId = existing.sessionId,
                    messageOrder = context.message.orderKey,
                    screenGeneration = screenGeneration
                )
                FishAudioTagPolicy.analyze(
                    originalText = existing.effectiveSynthesisText,
                    taggedText = editedTaggedText,
                    mode = FishAudioTagPolicy.markerMode(fishModelId)
                ).getOrThrow()
                checkNotNull(credentials.forCurrentCall()) { "Fish Audio API Key 未配置" }
                updateBatch(batchId) {
                    it.copy(
                        phase = VoiceGenerationPhase.SYNTHESIZING,
                        taggingSkipped = true
                    )
                }
                val artifactId = UUID.randomUUID().toString()
                val audio = networkWork(batchId, existing.sessionId, context.card.id, existing.messageId) {
                    ttsSlots.withPermit {
                        fishAudioService.synthesize(
                                    modelId = fishModelId,
                            referenceId = currentBinding.referenceId,
                            text = editedTaggedText.trim(),
                            sessionId = existing.sessionId,
                            voiceId = artifactId,
                            onRetry = { attempt, wait -> updateBatch(batchId) {
                                it.copy(retryNotice = "语音请求暂时被拒绝，${wait / 1000} 秒后重试（${attempt + 1}/3）",
                                    rejectedRetryCount = it.rejectedRetryCount + 1)
                            } }
                        ) { progress ->
                            updateBatch(batchId) {
                                it.copy(receivedBytes = progress.bytesReceived)
                            }
                        }
                    }
                }
                val replacement = existing.copy(
                    taggedText = editedTaggedText.trim(),
                    characterId = currentCharacter.id,
                    characterName = currentCharacter.name,
                    voice = currentBinding,
                    fishModelId = fishModelId,
                    audioPath = audio.path,
                    durationMs = audio.durationMs,
                    byteLength = audio.byteLength,
                    updatedAt = System.currentTimeMillis()
                )
                try {
                    currentCoroutineContext().ensureActive()
                    withContext(NonCancellable) { persistPublishedVoice(replacement, context.message) }
                } catch (error: Throwable) {
                    releaseArtifact(audio.path)
                    throw error
                }
                withContext(NonCancellable) { playback.withVoiceReleased(existing.id) { releaseArtifact(existing.audioPath) } }
                mutableFeedback.value = DesktopVoiceFeedback(replacement.sessionId, replacement.messageId, replacement.id, batchId, "「${replacement.characterName}」录音替换成功")
                removeBatch(batchId)
                finishAutoPlay(batchId, listOf(replacement))
        }
        registerJob(batchId, job)
        return batchId
    }

    /** Explicit new take, distinct from regenerate(existing ID)'s replacement contract. */
    fun generateAdditional(sessionId: String, messageId: String, anchorId: String?, narratorCharacterId: String?,
        originGeneration: Long = foregroundGeneration.get(), authorizedFishModelId: String? = null): String =
        launchBatch(sessionId, messageId, originGeneration) { batchId, screenGeneration ->
            val context = loadContext(sessionId, messageId)
            val target = resolveTargets(context, narratorCharacterId).firstOrNull { it.anchorId == anchorId }
                ?: error("源片段已变化；请从当前片段重新生成")
            registerAutoPlay(batchId, context, screenGeneration)
            runGeneration(batchId, context, listOf(target), false, authorizedFishModelId)
        }

    fun resolveTextConfirmation(batchId: String, useAiText: Boolean) {
        synchronized(admission) {
        val pending = pendingTextConfirmations.remove(batchId) ?: return@synchronized
        updateBatch(batchId) {
            it.copy(
                phase = VoiceGenerationPhase.QUEUED,
                textConfirmations = emptyList()
            )
        }
        val job = launchVoiceJob(batchId, predecessor = jobs[batchId], frozenCredential = pending.credential) {
                val confirmedText = if (useAiText) {
                    pending.tagResult.confirmationRequiredById
                } else {
                    emptyMap()
                }
                val rejectedErrors = if (useAiText) {
                    emptyMap()
                } else {
                    pending.tagResult.confirmationRequiredById.keys.associateWith {
                        "用户未采用 AI 改写文本"
                    }
                }
                runSynthesis(
                    batchId = batchId,
                    context = pending.context,
                    targets = pending.targets,
                    fishModelId = pending.fishModelId,
                    synthesisTextById = pending.synthesisTextById,
                    taggedTextById = pending.tagResult.taggedTextById + confirmedText,
                    initialErrors = pending.tagResult.errorsById + rejectedErrors,
                    playAllMessageVoices = pending.playAllMessageVoices
                )
        }
        registerJob(batchId, job)
        }
    }

    fun cancel(batchId: String) = synchronized(admission) {
        if (pendingTextConfirmations.remove(batchId) != null) {
            markCancelled(batchId)
            scope.launch { finishAutoPlay(batchId, null) }
        }
        stageJobs.filterValues { it == batchId }.keys.forEach { it.cancel() }
    }

    suspend fun cancelAndJoinForMessage(sessionId: String, messageId: String) {
        cancelAndJoinMatching { state ->
            (state.sessionId == sessionId && state.messageId == messageId) || state.sessionId.isEmpty()
        }
    }

    suspend fun cancelAndJoinForSession(sessionId: String) {
        cancelAndJoinMatching { state -> state.sessionId == sessionId || state.sessionId.isEmpty() }
    }

    fun dismiss(batchId: String) {
        if (jobs[batchId]?.isActive == true) return
        removeBatch(batchId)
    }

    fun playFrom(
        voice: GeneratedVoiceMessage,
        orderedVisibleVoices: List<GeneratedVoiceMessage>,
        originGeneration: Long = foregroundGeneration.get(),
        backgroundControl: Boolean = false,
    ): Job {
        val sequence = VoicePlaybackQueuePolicy.sequenceFrom(voice, orderedVisibleVoices)
        val requestedGeneration = originGeneration
        val admission = playback.admissionToken()
        return scope.launch {
            fun eligible() = (backgroundControl || foregroundSessionId == voice.sessionId) && foregroundGeneration.get() == requestedGeneration
            if (!eligible()) return@launch
            // Recheck inside the autoplay mutex: maintenance/leave may invalidate a click
            // after the initial check while it is waiting to clear the automatic queue.
            val manualGeneration = autoPlayMutex.withLock {
                if (!eligible()) null
                else { pendingAutoPlay.clear(); foregroundGeneration.incrementAndGet() }
            } ?: return@launch
            playback.playSequence(sequence, admission, toggleCurrent = true) {
                (backgroundControl || foregroundSessionId == voice.sessionId) && foregroundGeneration.get() == manualGeneration
            }
        }
    }

    private val mutableFeedback = kotlinx.coroutines.flow.MutableStateFlow<DesktopVoiceFeedback?>(null)
    val feedback = mutableFeedback.asStateFlow()
    fun dismissFeedback(expected: DesktopVoiceFeedback) { mutableFeedback.compareAndSet(expected, null) }

    suspend fun stopPlaybackAndJoin() {
        clearAutoPlay()
        playback.stop()
    }
    fun stopPlayback() { scope.launch { stopPlaybackAndJoin() } }

    fun deleteVoice(voiceId: String) {
        scope.launch {
            val existing = voiceRepository.get(voiceId) ?: return@launch
            cancelAndJoinForMessage(existing.sessionId, existing.messageId)
            playback.stop()
            voiceRepository.delete(voiceId)?.let { releaseArtifact(it.audioPath) }
        }
    }

    private fun launchBatch(
        sessionId: String,
        messageId: String,
        originGeneration: Long,
        block: suspend (batchId: String, foregroundGeneration: Long) -> Unit
    ): String {
        val batchId = UUID.randomUUID().toString()
        setBatch(
            VoiceGenerationBatchState(
                id = batchId,
                sessionId = sessionId,
                messageId = messageId,
                phase = VoiceGenerationPhase.QUEUED
            )
        )
        val screenGeneration = originGeneration
        val job = launchVoiceJob(batchId) {
                block(batchId, screenGeneration)
        }
        registerJob(batchId, job)
        return batchId
    }

    private suspend fun runGeneration(
        batchId: String,
        context: GenerationContext,
        targets: List<VoiceGenerationTarget>,
        playAllMessageVoices: Boolean,
        authorizedFishModelId: String? = null,
    ) {
        val settings = settingsRepository.getAppSettings()
        val fishModelId = strictFishModel(settings.fishAudioTtsModelId, authorizedFishModelId)
        val shouldGenerateTags =
            VoiceGenerationPolicy.shouldGenerateAiTags(context.audiobookEnabled)
        val targetLanguage = context.session.voiceLanguage?.trim().orEmpty()
        val translationRequested = targetLanguage.isNotEmpty()
        val originalTextById = targets.associate { target ->
            target.targetId to target.segment.spokenText
        }
        val assistantPromptContext = VoiceAnchorPolicy.promptContextText(
            context.message.displayContent, context.message.displayActionOptionsFormat
        )
        if (!shouldGenerateTags && !translationRequested) {
            updateBatch(batchId) {
                it.copy(
                    phase = VoiceGenerationPhase.SYNTHESIZING,
                    totalCount = targets.size,
                    taggingSkipped = true
                )
            }
            runSynthesis(
                batchId = batchId,
                context = context,
                targets = targets,
                fishModelId = fishModelId,
                synthesisTextById = originalTextById,
                taggedTextById = originalTextById,
                initialErrors = emptyMap(),
                playAllMessageVoices = playAllMessageVoices
            )
            return
        }
        val tagModel = if (settings.voiceTagModelId.isNullOrBlank()) {
            modelResolver.resolveChatModel(context.session.modelId, settings)
                ?: error("当前会话没有可用对话模型")
        } else {
            modelResolver.resolveAuxiliaryTextModelExact(settings.voiceTagModelId, settings)
                ?: error("所选语音翻译/标签模型已失效，请在设置中重新选择")
        }
        require(tagModel.hasConfiguredAuthentication(settings)) {
            "语音翻译/标签模型/API Key 未配置"
        }
        var synthesisTextById = originalTextById
        var errorsById = emptyMap<String, String>()
        if (translationRequested) {
            updateBatch(batchId) {
                it.copy(
                    phase = VoiceGenerationPhase.TRANSLATING,
                    totalCount = targets.size,
                    translationRequested = true,
                    modelStreamText = ""
                )
            }
            val translationResult = networkWork(batchId, context.session.id, context.card.id, context.message.id) {
                tagService.translate(
                    modelConfig = tagModel,
                    targetLanguage = targetLanguage,
                    previousUserMessage = context.previousUserMessage,
                    assistantResponse = assistantPromptContext,
                    inputs = targets.map { it.toTagInput() },
                    onDelta = { delta ->
                        updateBatch(batchId) { state ->
                            state.copy(modelStreamText = state.modelStreamText + delta)
                        }
                    }
                )
            }
            synthesisTextById = translationResult.translatedTextById
            errorsById = translationResult.errorsById
            if (synthesisTextById.isEmpty()) {
                updateBatch(batchId) {
                    it.copy(
                        phase = VoiceGenerationPhase.FAILED,
                        modelStreamText = "",
                        errors = errorsById
                    )
                }
                finishAutoPlay(batchId, null)
                return
            }
        }
        if (!shouldGenerateTags) {
            updateBatch(batchId) {
                it.copy(
                    phase = VoiceGenerationPhase.SYNTHESIZING,
                    totalCount = targets.size,
                    modelStreamText = "",
                    translationRequested = translationRequested,
                    taggingSkipped = true,
                    errors = errorsById
                )
            }
            runSynthesis(
                batchId = batchId,
                context = context,
                targets = targets,
                fishModelId = fishModelId,
                synthesisTextById = synthesisTextById,
                taggedTextById = synthesisTextById,
                initialErrors = errorsById,
                playAllMessageVoices = playAllMessageVoices
            )
            return
        }
        updateBatch(batchId) {
            it.copy(
                phase = VoiceGenerationPhase.TAGGING,
                totalCount = targets.size,
                modelStreamText = "",
                translationRequested = translationRequested,
                errors = errorsById
            )
        }
        val tagResult = networkWork(batchId, context.session.id, context.card.id, context.message.id) {
            tagService.generate(
                modelConfig = tagModel,
                fishModelId = fishModelId,
                previousUserMessage = context.previousUserMessage,
                assistantResponse = assistantPromptContext,
                inputs = targets.mapNotNull { target ->
                    synthesisTextById[target.targetId]?.let { text ->
                        target.toTagInput(text)
                    }
                },
                onDelta = { delta ->
                    updateBatch(batchId) { state ->
                        state.copy(modelStreamText = state.modelStreamText + delta)
                    }
                }
            )
        }
        val combinedTagResult = tagResult.copy(
            errorsById = errorsById + tagResult.errorsById
        )
        if (combinedTagResult.confirmationRequiredById.isNotEmpty()) {
            val targetById = targets.associateBy(VoiceGenerationTarget::targetId)
            val confirmations = combinedTagResult.confirmationRequiredById.mapNotNull { (targetId, text) ->
                targetById[targetId]?.let { target ->
                    VoiceTextConfirmationState(
                        targetId = targetId,
                        characterName = target.character.name,
                        originalText = synthesisTextById[targetId]
                            ?: target.segment.spokenText,
                        proposedTaggedText = text
                    )
                }
            }
            pendingTextConfirmations[batchId] = PendingVoiceTextConfirmation(
                credential = credentials.currentCall(),
                context = context,
                targets = targets,
                fishModelId = fishModelId,
                synthesisTextById = synthesisTextById,
                tagResult = combinedTagResult,
                playAllMessageVoices = playAllMessageVoices
            )
            updateBatch(batchId) {
                it.copy(
                    phase = VoiceGenerationPhase.AWAITING_TEXT_CONFIRMATION,
                    modelStreamText = "",
                    textConfirmations = confirmations,
                    errors = combinedTagResult.errorsById
                )
            }
            return
        }
        runSynthesis(
            batchId = batchId,
            context = context,
            targets = targets,
            fishModelId = fishModelId,
            synthesisTextById = synthesisTextById,
            taggedTextById = combinedTagResult.taggedTextById,
            initialErrors = combinedTagResult.errorsById,
            playAllMessageVoices = playAllMessageVoices
        )
    }

    private suspend fun runSynthesis(
        batchId: String,
        context: GenerationContext,
        targets: List<VoiceGenerationTarget>,
        fishModelId: String,
        synthesisTextById: Map<String, String>,
        taggedTextById: Map<String, String>,
        initialErrors: Map<String, String>,
        playAllMessageVoices: Boolean
    ) {
        updateBatch(batchId) {
            it.copy(
                phase = VoiceGenerationPhase.SYNTHESIZING,
                modelStreamText = "",
                textConfirmations = emptyList(),
                errors = initialErrors
            )
        }
        if (taggedTextById.isEmpty()) {
            updateBatch(batchId) { it.copy(phase = VoiceGenerationPhase.FAILED) }
            finishAutoPlay(batchId, null)
            return
        }
        checkNotNull(credentials.forCurrentCall()) { "Fish Audio API Key 未配置" }
        networkWork(batchId, context.session.id, context.card.id, context.message.id) {
            val bytesByTarget = ConcurrentHashMap<String, Long>()
            val completedTargets = AtomicInteger(0)
            val results = supervisorScope {
                targets.mapNotNull { target ->
                    val taggedText = taggedTextById[target.targetId]
                    if (taggedText == null) {
                        null
                    } else {
                        async {
                            val result = synthesizeTarget(
                                fishModelId = fishModelId,
                                target = target,
                                synthesisText = synthesisTextById[target.targetId]
                                    ?: target.segment.spokenText,
                                taggedText = taggedText,
                                onRetry = { attempt, wait -> updateBatch(batchId) {
                                    it.copy(retryNotice = "语音请求暂时被拒绝，${wait / 1000} 秒后重试（${attempt + 1}/3）",
                                        rejectedRetryCount = it.rejectedRetryCount + 1)
                                } },
                                onBytes = { bytes ->
                                    bytesByTarget[target.targetId] = bytes
                                    updateBatch(batchId) {
                                        it.copy(receivedBytes = bytesByTarget.values.sum())
                                    }
                                }
                            )
                            if (result.voice != null) {
                                val completed = completedTargets.incrementAndGet()
                                updateBatch(batchId) { it.copy(completedCount = completed) }
                            }
                            result
                        }
                    }
                }.awaitAll()
            }
            val generationErrors = results.mapNotNull { result ->
                result.error?.let { result.target.targetId to it }
            }.toMap()
            val allErrors = initialErrors + generationErrors
            val completedCount = results.count { it.voice != null }
            updateBatch(batchId) {
                it.copy(completedCount = completedCount, errors = allErrors)
            }
            if (allErrors.isNotEmpty()) {
                updateBatch(batchId) { it.copy(phase = VoiceGenerationPhase.FAILED) }
                finishAutoPlay(batchId, null)
            } else {
                finishSuccessfulBatch(
                    batchId,
                    context,
                    playAllMessageVoices,
                    results.mapNotNull(TargetGenerationResult::voice)
                )
            }
        }
    }

    private suspend fun synthesizeTarget(
        fishModelId: String,
        target: VoiceGenerationTarget,
        synthesisText: String,
        taggedText: String,
        onRetry: (Int, Long) -> Unit,
        onBytes: (Long) -> Unit
    ): TargetGenerationResult = try {
        val binding = checkNotNull(target.character.fishAudioVoice)
        val artifactId = UUID.randomUUID().toString()
        val audio = ttsSlots.withPermit {
            fishAudioService.synthesize(
                modelId = fishModelId,
                referenceId = binding.referenceId,
                text = taggedText,
                sessionId = target.message.sessionId,
                voiceId = artifactId,
                onRetry = onRetry
            ) { progress -> onBytes(progress.bytesReceived) }
        }
        try {
            currentCoroutineContext().ensureActive()
            val voice = GeneratedVoiceMessage.create(
                sessionId = target.message.sessionId,
                messageId = target.message.id,
                messageVersionId = MessageAlternativeVersionPolicy.activeVersionId(target.message),
                anchorId = target.anchorId,
                sourceOrder = target.sourceOrder,
                sourceSegmentKind = target.sourceKind,
                sourceSpeakerName = target.segment.speakerName.orEmpty(),
                sourceText = target.segment.spokenText,
                synthesisText = synthesisText,
                taggedText = taggedText,
                characterId = target.character.id,
                characterName = target.character.name,
                voice = binding,
                fishModelId = fishModelId,
                audioPath = audio.path,
                durationMs = audio.durationMs,
                byteLength = audio.byteLength
            )
            withContext(NonCancellable) { persistPublishedVoice(voice, target.message) }
            TargetGenerationResult(target, voice = voice)
        } catch (error: Throwable) {
            withContext(NonCancellable) { releaseArtifact(audio.path) }
            throw error
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        TargetGenerationResult(target, error = error.message ?: error.javaClass.simpleName)
    }

    private suspend fun finishSuccessfulBatch(
        batchId: String,
        context: GenerationContext,
        playAllMessageVoices: Boolean,
        generatedVoices: List<GeneratedVoiceMessage> = emptyList()
    ) {
        val currentMessage = chatRepository.getMessage(
            context.message.id,
            context.session.id
        )
        val generatedVersionId = MessageAlternativeVersionPolicy.activeVersionId(context.message)
        val currentVersionStillVisible = currentMessage != null &&
            MessageAlternativeVersionPolicy.activeVersionId(currentMessage) == generatedVersionId
        val voices = if (!currentVersionStillVisible) {
            emptyList()
        } else if (playAllMessageVoices) {
            currentMessage
                .let { visibleMessage ->
                    voiceRepository.placementsForMessage(visibleMessage).map { it.voice }
                }
        } else {
            generatedVoices.sortedBy(GeneratedVoiceMessage::createdAt)
        }
        removeBatch(batchId)
        finishAutoPlay(batchId, voices)
    }

    private suspend fun loadContext(sessionId: String, messageId: String): GenerationContext {
        val session = chatRepository.getSession(sessionId) ?: error("会话不存在")
        val message = chatRepository.getMessage(messageId, sessionId) ?: error("消息不存在")
        require(message.role == MessageRole.ASSISTANT) { "只支持助手消息生成语音" }
        val originalCard = characterRepository.getById(session.characterCardId) ?: error("角色卡不存在")
        val card = com.example.chatbar.domain.chat.SessionCharacterParticipationPolicy.effectiveCard(session, originalCard)
        val settings = settingsRepository.getAppSettings()
        val previousUser = chatRepository.getMessages(sessionId)
            .filter { it.role == MessageRole.USER && it.orderKey < message.orderKey }
            .maxWithOrNull(ChatMessage.TimelineComparator)
            ?.displayContent
            .orEmpty()
        return GenerationContext(
            session = session,
            message = message,
            card = card,
            previousUserMessage = previousUser,
            audiobookEnabled = VoiceGenerationPolicy.audiobookEnabled(session, settings),
            segmentedBubblesEnabled = settings.assistantSegmentedBubblesEnabled
        )
    }

    private suspend fun resolveTargets(
        context: GenerationContext,
        narratorCharacterId: String?
    ): List<VoiceGenerationTarget> {
        val segments = VoiceGenerationPolicy.generationSegments(
            content = context.message.displayContent,
            audiobookEnabled = context.audiobookEnabled,
            segmentedBubblesEnabled = context.segmentedBubblesEnabled,
            actionOptionsFormat = context.message.displayActionOptionsFormat
        )
        if (VoiceGenerationPolicy.requiresNarratorSelection(context.card, segments)) {
            require(
                narratorCharacterId != null &&
                    context.card.characters.any {
                        it.id == narratorCharacterId && it.fishAudioVoice != null
                    }
            ) {
                "多角色卡需要先选择朗读音色"
            }
        }
        if (segments.singleOrNull()?.sourceScope == VoiceSourceScope.WHOLE_MESSAGE) {
            val segment = segments.single()
            val character = VoiceGenerationPolicy.resolveCharacter(
                context.card,
                segment,
                narratorCharacterId
            ) ?: return emptyList()
            return listOf(
                VoiceGenerationTarget(
                    message = context.message,
                    segment = segment,
                    targetId = "${context.message.id}::whole-message",
                    anchorId = null,
                    sourceOrder = 0L,
                    character = character,
                    sourceKind = VoiceGenerationPolicy.sourceKind(segment)
                )
            )
        }

        val segmentByIndex = segments.associateBy(CurrentVoiceSegment::segmentIndex)
        val anchors = voiceRepository.ensureAnchors(context.message)
        return anchors.mapNotNull { anchored ->
            val segment = segmentByIndex[anchored.segment.segmentIndex]
                ?: return@mapNotNull null
            val character = VoiceGenerationPolicy.resolveCharacter(
                context.card,
                segment,
                narratorCharacterId
            ) ?: return@mapNotNull null
            VoiceGenerationTarget(
                message = context.message,
                segment = segment,
                targetId = anchored.anchor.id,
                anchorId = anchored.anchor.id,
                sourceOrder = anchored.anchor.sourceOrder,
                character = character,
                sourceKind = VoiceGenerationPolicy.sourceKind(segment)
            )
        }
    }

    private suspend fun registerAutoPlay(
        batchId: String,
        context: GenerationContext,
        screenGeneration: Long
    ) {
        registerAutoPlay(
            batchId = batchId,
            sessionId = context.session.id,
            messageOrder = context.message.orderKey,
            screenGeneration = screenGeneration
        )
    }

    private suspend fun registerAutoPlay(
        batchId: String,
        sessionId: String,
        messageOrder: Long,
        screenGeneration: Long
    ) {
        autoPlayMutex.withLock {
            pendingAutoPlay[batchId] = PendingAutoPlay(
                batchId = batchId,
                sessionId = sessionId,
                messageOrder = messageOrder,
                foregroundGeneration = screenGeneration,
                createdAt = System.currentTimeMillis()
            )
        }
    }

    private suspend fun finishAutoPlay(
        batchId: String,
        voices: List<GeneratedVoiceMessage>?,
        expectedJob: Job? = null,
    ) {
        suspend fun finish() {
            autoPlayMutex.withLock {
                if (expectedJob != null && jobs[batchId] !== expectedJob) return@withLock
                val pending = pendingAutoPlay[batchId] ?: return@withLock
                if (pending.terminal && pending.voices == voices) return@withLock
                pendingAutoPlay[batchId] = pending.copy(terminal = true, voices = voices)
                drainAutoPlayLocked()
            }
        }
        // Cancellation must retire an existing confirmation/playback reservation as well.
        if (voices == null) withContext(NonCancellable) { finish() } else finish()
    }

    private suspend fun drainAutoPlayLocked() {
        while (true) {
            val next = pendingAutoPlay.values.minWithOrNull(
                compareBy<PendingAutoPlay>(PendingAutoPlay::messageOrder)
                    .thenBy(PendingAutoPlay::createdAt)
            ) ?: return
            if (!next.terminal) return
            pendingAutoPlay.remove(next.batchId)
            val shouldPlay = next.voices?.isNotEmpty() == true &&
                foregroundSessionId == next.sessionId &&
                foregroundGeneration.get() == next.foregroundGeneration
            if (shouldPlay) {
                val accepted = playback.enqueueSequence(checkNotNull(next.voices)) {
                    foregroundSessionId == next.sessionId && foregroundGeneration.get() == next.foregroundGeneration
                }
                if (!accepted && playback.state.value.sessionId?.let { it != next.sessionId } == true) {
                    val voice = next.voices!!.first()
                    mutableFeedback.value = DesktopVoiceFeedback(next.sessionId, voice.messageId, voice.id, next.batchId,
                        "录音已保存；另一会话正在播放，未加入当前播放队列")
                }
            }
        }
    }

    private suspend fun clearAutoPlay(): Long = autoPlayMutex.withLock {
        val generation = foregroundGeneration.incrementAndGet()
        pendingAutoPlay.clear()
        generation
    }

    private fun setBatch(state: VoiceGenerationBatchState) {
        _batches.update { current -> current.filterNot { it.id == state.id } + state }
    }

    private suspend fun cancelAndJoinMatching(
        predicate: (VoiceGenerationBatchState) -> Boolean
    ) {
        val targetIds = _batches.value.filter(predicate).map(VoiceGenerationBatchState::id)
        targetIds.forEach(::cancel)
        stageJobs.filterValues { it in targetIds }.keys.toList().joinAll()
    }

    private fun updateBatch(
        batchId: String,
        transform: (VoiceGenerationBatchState) -> VoiceGenerationBatchState
    ) {
        _batches.update { current ->
            current.map { if (it.id == batchId) {
                val next = transform(it)
                if (next.phase in setOf(VoiceGenerationPhase.FAILED, VoiceGenerationPhase.CANCELLED)) {
                    next.copy(retryNotice = null)
                } else next
            } else it }
        }
    }

    private fun removeBatch(batchId: String) {
        pendingTextConfirmations.remove(batchId)
        _batches.update { current -> current.filterNot { it.id == batchId } }
    }

    private fun failBatch(batchId: String, error: Throwable) {
        updateBatch(batchId) {
            it.copy(
                phase = VoiceGenerationPhase.FAILED,
                modelStreamText = "",
                errors = it.errors + ("batch" to (error.message ?: error.javaClass.simpleName))
            )
        }
    }

    private fun markCancelled(batchId: String) {
        updateBatch(batchId) {
            it.copy(phase = VoiceGenerationPhase.CANCELLED, modelStreamText = "")
        }
    }

    private data class GenerationContext(
        val session: ChatSession,
        val message: ChatMessage,
        val card: CharacterCard,
        val previousUserMessage: String,
        val audiobookEnabled: Boolean,
        val segmentedBubblesEnabled: Boolean
    )

    private fun VoiceGenerationTarget.toTagInput(
        text: String = segment.spokenText
    ): VoiceTagInput = VoiceTagInput(
        id = targetId,
        text = text,
        characterName = character.name,
        speakingStyle = character.speakingStyle
    )

    private fun normalizeVoiceText(value: String): String =
        value.replace(Regex("\\s+"), " ").trim()
}
