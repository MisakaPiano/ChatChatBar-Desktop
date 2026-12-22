package com.example.chatbar.desktop

import com.example.chatbar.data.local.entity.*
import com.example.chatbar.data.repository.*
import com.example.chatbar.domain.chat.*
import com.example.chatbar.domain.model.EffectiveModelResolver
import com.example.chatbar.domain.voice.*
import com.example.chatbar.data.operation.AppDataOperationGate
import com.example.chatbar.data.operation.NoOpAppDataOperationGate
import java.nio.file.*
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** App-owned formal voice feature. No automatic synthesis on assistant completion.
 * All entry points re-read ownership before network work or destructive mutation.
 */
internal class DesktopChatVoiceRuntime(
    private val chats: ChatRepository, private val characters: CharacterRepository,
    private val settings: SettingsRepository, private val models: EffectiveModelResolver,
    val repository: VoiceMessageRepository, val audio: DesktopVoiceAudioStore,
    credentials: DesktopFishAudioCredentials, output: DesktopAudioOutput,
    private val picker: DesktopFilePicker = UnconfiguredDesktopFilePicker,
    private val gate: AppDataOperationGate = NoOpAppDataOperationGate,
    private val sourceBusy: (String, String) -> Boolean = { _, _ -> false },
    transportOverride: DesktopFishVoiceTransport? = null,
    textGateway: FishVoiceTextGateway? = null,
    private val uiPreferences: kotlinx.coroutines.flow.StateFlow<DesktopChatUiPreferences>? = null,
    private val diagnostics: DesktopTransportDiagnosticsOwner? = null,
    withPlaybackOperation: suspend (suspend () -> Unit) -> Unit = { it() },
) {
    private val textTransport = lazy { OpenAiStreamingTransport(
        experimentalApiModeEnabled = { settings.currentAppSettings.experimentalApiModeEnabled },
        allowCleartextHttp = { settings.currentAppSettings.allowCleartextModelApi }) }
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + Dispatchers.IO)
    private val mutation = Mutex()
    private val transport = transportOverride ?: DesktopFishVoiceTransport(credentials, audio, diagnostics = diagnostics)
    val playback = DesktopVoicePlayback(audio, output, gate,
        continuousForSession = uiPreferences?.let { preferences -> { session -> preferences.value.continuousPlaybackFor(session) } },
        withPlaybackOperation = withPlaybackOperation)
    val coordinator = DesktopFishGenerationCoordinator(scope, chats, characters, settings, repository, credentials,
        transport, FishAudioTagService(textGateway ?: DesktopFishAuxiliaryGateway(diagnostics) { messages, config, log ->
            textTransport.value.streamFishVoice(messages, config, log)
        }), models, audio, playback, gate)
    private val mutableNotice = MutableStateFlow<String?>(null)
    val notice = mutableNotice.asStateFlow()
    private var closed = false
    private val foregroundLock = Any()
    @Volatile private var foregroundDrain: Job? = null
    init { uiPreferences?.let { preferences -> scope.launch {
        preferences.collect { playback.setContinuousPlayback(it.continuousPlaybackFor(playback.state.value.sessionId)) }
    } } }

    fun seek(voiceId: String, positionMs: Long) { scope.launch {
        guarded { playback.seekTo(voiceId, positionMs) }
    } }

    fun selectedFishModelId(): String = settings.currentAppSettings.fishAudioTtsModelId

    fun effectiveAudiobook(session: ChatSession): Boolean = VoiceGenerationPolicy.audiobookEnabled(session, settings.currentAppSettings)
    fun dismissNotice(expected: String) { mutableNotice.compareAndSet(expected, null) }
    suspend fun playbackSourceTitle(sessionId: String?): String = sessionId?.let { chats.getSession(it)?.title } ?: "语音播放"
    fun pauseOrClose() { scope.launch { if (playback.state.value.playing) playback.pause() else coordinator.stopPlayback() } }
    fun pausePlayback() { scope.launch { guarded { playback.pause() } } }
    fun resumePlayback() {
        val token = playbackIntent()
        scope.launch { playback.resume { !closed && playbackIntent() == token } }
    }
    fun playbackIntent(): Long = coordinator.foregroundToken()
    fun foreground(sessionId: String?): Job = synchronized(foregroundLock) {
        coordinator.setForegroundSession(sessionId)
        val previous = foregroundDrain
        // Leaving the chat invalidates late generation/autoplay intent, not existing local audio.
        scope.launch { previous?.join() }.also { foregroundDrain = it }
    }

    suspend fun generate(expected: ChatMessage, narrator: String?, segment: Int? = null,
        auxiliaryAuthorized: Boolean = false, replace: GeneratedVoiceMessage? = null,
        editedTaggedText: String? = null, additional: GeneratedVoiceMessage? = null,
        originGeneration: Long = playbackIntent()): String? =
        generate(expected, narrator, segment, auxiliaryAuthorized, replace, editedTaggedText,
            additional, originGeneration, authorizedFishModelId = null)

    suspend fun generate(expected: ChatMessage, narrator: String?, segment: Int? = null,
        auxiliaryAuthorized: Boolean = false, replace: GeneratedVoiceMessage? = null,
        editedTaggedText: String? = null, additional: GeneratedVoiceMessage? = null,
        originGeneration: Long = playbackIntent(), authorizedFishModelId: String?): String? = guarded {
        foregroundDrain?.join()
        gate.withNormalOperation { mutation.withLock {
            check(!closed && !sourceBusy(expected.sessionId, expected.id)) { "当前消息正在修改，请稍后操作" }
            val current = chats.getMessage(expected.id, expected.sessionId) ?: error("消息已不存在")
            check(current == expected) { "消息已变化；请重新打开语音操作" }
            val session = chats.getSession(current.sessionId) ?: error("会话已不存在")
            val configured = settings.getAppSettings()
            check(authorizedFishModelId == null || configured.fishAudioTtsModelId == authorizedFishModelId) { "Fish 模型已变化；请重新打开并确认语音操作" }
            val needsAuxiliary = !VoiceGenerationPolicy.audiobookEnabled(session, configured) || !session.voiceLanguage.isNullOrBlank()
            check(replace != null || !needsAuxiliary || auxiliaryAuthorized) { "翻译或标签需要明确授权所选辅助模型" }
            if (replace != null) {
                check(repository.get(replace.id) == replace && replace.messageId == current.id && replace.sessionId == current.sessionId)
                coordinator.regenerate(replace.id, checkNotNull(editedTaggedText), originGeneration, authorizedFishModelId)
            } else if (additional != null) {
                check(repository.get(additional.id) == additional && additional.messageId == current.id && additional.sessionId == current.sessionId)
                coordinator.generateAdditional(current.sessionId, current.id, additional.anchorId, narrator, originGeneration, authorizedFishModelId)
            } else if (segment == null) coordinator.generateWhole(current.sessionId, current.id, narrator, originGeneration, authorizedFishModelId)
            else coordinator.generateSingle(current.sessionId, current.id, segment, narrator, originGeneration, authorizedFishModelId)
        } }
    }

    suspend fun <T> mutateMessage(sessionId: String, messageId: String, block: suspend () -> T): T =
        mutation.withLock {
            check(!closed)
            coordinator.stopPlaybackAndJoin()
            coordinator.cancelAndJoinForMessage(sessionId, messageId)
            // Existing message/image owners acquire their own normal/exclusive scopes.
            // Never wrap their cleanup in an outer normal lease (no upgrade deadlock).
            block()
        }

    /** Only callbacks confined to normal data access; resource cleanup keeps mutateMessage. */
    suspend fun <T> mutateNormalMessage(sessionId: String, messageId: String, block: suspend () -> T): T =
        gate.withNormalOperation { mutateMessage(sessionId, messageId, block) }

    /** Caller owns idle audio maintenance. Unrelated saved audio waiting for repair stays queued. */
    suspend fun <T> mutateRepairSource(sessionId: String, messageId: String, block: suspend () -> T): T =
        mutation.withLock {
            check(!closed)
            coordinator.cancelAndJoinForMessage(sessionId, messageId)
            playback.stopForMessage(sessionId, messageId)
            block()
        }

    /** P11 reserves the existing mutation owner while draining generation and native playback. */
    suspend fun <T> withSessionMaintenance(sessionId: String, block: suspend () -> T): T = mutation.withLock {
        check(!closed)
        coordinator.stopPlaybackAndJoin()
        coordinator.cancelAndJoinForSession(sessionId)
        block()
    }

    suspend fun <T> withCharacterParticipationChange(sessionId: String, block: suspend () -> T): T = gate.withNormalOperation { mutation.withLock {
        check(!closed)
        check(coordinator.batches.value.none { it.sessionId == sessionId && it.phase !in
            setOf(VoiceGenerationPhase.FAILED, VoiceGenerationPhase.CANCELLED) }) { "语音任务进行中，请完成或停止后再切换人物" }
        block()
    } }

    /** Automatic presence updates affect future admissions. Existing batches retain their immutable
     * GenerationContext/targets, confirmation text, bindings and recordings; no cancellation or TTS. */
    suspend fun withAutomaticParticipationUpdate(block: suspend () -> Unit) = gate.withNormalOperation { mutation.withLock {
        check(!closed)
        block()
    } }

    /** One global voice mutation lease for the complete affected roster; never cancel/replay a synthesis. */
    suspend fun <T> withSpeakerHistoryMutation(sessionIds: Set<String>, block: suspend () -> T): T = mutation.withLock {
        check(!closed)
        check(coordinator.batches.value.none { it.sessionId in sessionIds && it.phase !in
            setOf(VoiceGenerationPhase.FAILED, VoiceGenerationPhase.CANCELLED) }) { "语音任务进行中，历史人物改名保留待重试" }
        block()
    }

    /** Called only after the owning chat message was explicitly deleted. */
    suspend fun removeDeletedMessage(sessionId: String, messageId: String) = gate.withNormalOperation {
        check(chats.readMessageDurable(messageId, sessionId) is com.example.chatbar.data.local.JsonFileStorage.EntityReadResult.Missing) { "消息删除状态未知；录音已保留" }
        repository.initialize() // Strict Desktop inventory must be complete before metadata deletion.
        val removed = repository.deleteForMessage(messageId)
        removed.forEach { releaseIfUnreferenced(it.audioPath) }
    }

    /** Only explicitly removed source versions, after the owning mutation has committed. */
    suspend fun removeDeletedAlternatives(previous: ChatMessage, replacement: ChatMessage) = withContext(NonCancellable) {
        if (MessageAlternativeVersionPolicy.versions(previous).none { old ->
                MessageAlternativeVersionPolicy.versions(replacement).none { it.id == old.id }
            }) return@withContext
        gate.withNormalOperation {
            val observed = chats.readMessageDurable(replacement.id, replacement.sessionId)
            check(observed is com.example.chatbar.data.local.JsonFileStorage.EntityReadResult.Valid && observed.value == replacement) {
                "备选删除状态未知；录音已保留"
            }
            val removed = repository.deleteForRemovedVersions(previous, replacement)
            removed.map { it.audioPath }.distinct().forEach { releaseIfUnreferenced(it) }
        }
    }

    /** P11/deletion handoff: caller owns deletion of the session; no recursive directory cleanup. */
    suspend fun deleteSession(sessionId: String, deleteChat: suspend () -> Unit) = mutation.withLock {
            coordinator.stopPlaybackAndJoin(); coordinator.cancelAndJoinForSession(sessionId); repository.initialize()
            deleteChat()
            check(chats.readSessionDurable(sessionId) is com.example.chatbar.data.local.JsonFileStorage.EntityReadResult.Missing) { "会话删除状态未知；录音已保留" }
            gate.withNormalOperation { repository.deleteForSession(sessionId).forEach { releaseIfUnreferenced(it.audioPath) } }
    }

    suspend fun deleteVoice(expected: GeneratedVoiceMessage) = guarded { gate.withNormalOperation {
        mutateMessage(expected.sessionId, expected.messageId) {
            check(repository.get(expected.id) == expected) { "录音已变化；请重新确认" }
            repository.delete(expected.id)?.let { releaseIfUnreferenced(it.audioPath) }
            mutableNotice.value = "已删除所选录音"
        }
    } }
    private suspend fun releaseIfUnreferenced(path: String) = withContext(NonCancellable) {
        gate.withNormalOperation { if (!repository.isAudioReferenced(path)) audio.deleteIfOwned(path) else false }
    }
    suspend fun play(voice: GeneratedVoiceMessage, message: ChatMessage, originGeneration: Long = playbackIntent()) =
        playExisting(voice, message, originGeneration, backgroundControl = false)

    private suspend fun playExisting(voice: GeneratedVoiceMessage, message: ChatMessage,
        originGeneration: Long, backgroundControl: Boolean) = guarded {
        foregroundDrain?.join()
        gate.withNormalOperation { mutation.withLock {
            val current = chats.getMessage(message.id, message.sessionId) ?: error("消息已不存在")
            check(current == message)
            val currentVoices = repository.placementsForMessage(current).map { it.voice }
            check(currentVoices.any { it == voice }) { "录音归属或版本已变化；请重新选择" }
            // Desktop enhancement: only current versions in this session, skip user turns, no synthesis.
            val timeline = chats.getMessagesReadOnly(current.sessionId)
            val index = timeline.indexOfFirst { it.id == current.id && it == current }
            check(index >= 0) { "消息已变化；请重新选择" }
            val continuous = uiPreferences?.value?.continuousPlaybackFor(current.sessionId) ?: playback.continuousPlayback.value
            val visible = (if (continuous) timeline.drop(index) else listOf(current))
                .filter { it.role == MessageRole.ASSISTANT }
                .flatMap { repository.placementsForMessage(it).map { placement -> placement.voice } }
            check(visible.any { it.id == voice.id })
            coordinator.playFrom(voice, visible, originGeneration, backgroundControl)
        } }
    }
    /** Uses current-version repository placements, never a stale queue or a synthesis request. */
    fun adjacentPlayback(forward: Boolean): Job {
        val expected = playback.state.value.currentVoiceId
        val token = playbackIntent()
        return scope.launch { guarded {
            val playing = expected?.let { repository.get(it) } ?: return@guarded
            check(playback.state.value.currentVoiceId == expected) { "当前录音已变化，请重试" }
            val timeline = chats.getMessagesReadOnly(playing.sessionId).filter { it.role == MessageRole.ASSISTANT }
            val voices = timeline.flatMap { message -> repository.placementsForMessage(message).map { message to it.voice } }
            val index = voices.indexOfFirst { it.second == playing }
            check(index >= 0) { "录音归属或版本已变化；请重新选择" }
            val target = voices.getOrNull(index + if (forward) 1 else -1)
            if (target == null) mutableNotice.value = if (forward) "已经是最后一句录音" else "已经是第一句录音"
            else playExisting(target.second, target.first, token, backgroundControl = true)
        } }
    }
    fun stop() { coordinator.stopPlayback() }
    suspend fun stopForMaintenance() { coordinator.stopPlaybackAndJoin() }
    fun generationSegments(message: ChatMessage, session: ChatSession?, segmented: Boolean): List<CurrentVoiceSegment> =
        if (session == null) emptyList() else VoiceGenerationPolicy.generationSegments(message.displayContent,
            VoiceGenerationPolicy.audiobookEnabled(session, settings.currentAppSettings), segmented, message.displayActionOptionsFormat)

    suspend fun save(voice: GeneratedVoiceMessage, chatTitle: String) = guarded {
        val destination = withContext(Dispatchers.IO) {
            picker.pickSaveFile(DesktopFileType("MP3 音频", listOf("mp3")), buildVoiceDownloadFileName(chatTitle, voice.characterName))
        } ?: return@guarded
        gate.withNormalOperation { withContext(Dispatchers.IO) {
            val source = audio.verify(voice.audioPath)
            val target = destination.toAbsolutePath().normalize()
            check(!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) { "目标文件已存在；请选择新文件名" }
            check(target.parent.toRealPath() == target.parent)
            val part = target.resolveSibling(".${UUID.randomUUID()}.part")
            try {
                Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS).use { input ->
                    Files.newOutputStream(part, StandardOpenOption.CREATE_NEW).use { output ->
                        val bytes = ByteArray(16384); var copied = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(bytes); if (n < 0) break
                            check(n <= voice.byteLength - copied); output.write(bytes, 0, n); copied += n
                        }
                        check(copied == voice.byteLength)
                    }
                }
                audio.verify(voice.audioPath); currentCoroutineContext().ensureActive()
                Files.move(part, target, StandardCopyOption.ATOMIC_MOVE)
                mutableNotice.value = "MP3 已保存；未向 QQ 或其他联系人发送"
            } finally { Files.deleteIfExists(part) }
        } }
    }

    private suspend fun <T> guarded(block: suspend () -> T): T? = try { block() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { mutableNotice.value = e.message ?: "语音操作失败；已有音频已保留"; null }

    suspend fun closeAndDrain() = withContext(NonCancellable) {
        closed = true
        coordinator.closeAndDrain(); job.cancelAndJoin()
        transport.closeAndDrain()
        if (textTransport.isInitialized()) textTransport.value.closeAndDrain()
        playback.closeAndDrain()
    }
}
