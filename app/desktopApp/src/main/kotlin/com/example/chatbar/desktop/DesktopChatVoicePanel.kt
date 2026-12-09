@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
package com.example.chatbar.desktop

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.delay
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Alignment
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import com.example.chatbar.data.local.entity.*
import com.example.chatbar.data.repository.VoiceMessagePlacement
import com.example.chatbar.domain.voice.*
import kotlinx.coroutines.launch

@Composable
internal fun rememberDesktopVoicePlacements(runtime: DesktopChatVoiceRuntime?, message: ChatMessage): List<VoiceMessagePlacement> {
    if (runtime == null || message.role != MessageRole.ASSISTANT) return emptyList()
    val records by runtime.repository.voices.collectAsState()
    var failed by remember(message) { mutableStateOf(false) }
    val result by produceState(emptyList<VoiceMessagePlacement>(), runtime, message, records) {
        try { value = runtime.repository.placementsForMessage(message); failed = false }
        catch (_: Exception) { value = emptyList(); failed = true }
    }
    if (failed) StatusText("语音记录读取失败；已有文件已保留", DesktopBootstrapColors.destructive)
    return result
}

@Composable
internal fun DesktopVoiceRows(runtime: DesktopChatVoiceRuntime?, message: ChatMessage,
    placements: List<VoiceMessagePlacement>, state: DesktopPrimaryChatState, contentWidthDp: Float? = null) {
    if (runtime == null || placements.isEmpty()) return
    val scope = rememberCoroutineScope()
    val playback by runtime.playback.state.collectAsState()
    placements.forEach { placement -> key(placement.voice.id) {
        val voice = placement.voice
        var menuAnchor by remember { mutableStateOf<Rect?>(null) }
        var bounds by remember { mutableStateOf(Rect.Zero) }
        var tagged by remember(voice.updatedAt) { mutableStateOf(voice.taggedText) }
        var confirm by remember { mutableStateOf<String?>(null) }
        DesktopRecordingRow(voice.id, voice.characterName, voice.durationMs, playback, contentWidthDp,
            onPlay = { val intent = runtime.playbackIntent(); scope.launch { runtime.play(voice, message, intent) } },
            onMenu = { menuAnchor = bounds },
            onSeek = { position -> runtime.seek(voice.id, position) },
            modifier = Modifier.onGloballyPositioned { bounds = it.boundsInWindow() }
                .onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) { event ->
                    if (event.buttons.isSecondaryPressed) { menuAnchor = bounds; event.changes.forEach { it.consume() } }
                })
        menuAnchor?.let { anchor ->
            DesktopChatContextPopup(anchor, listOf("录音" to listOf(
                DesktopChatMenuEntry("再生成", DesktopAppIcons.Refresh, true) { confirm = "additional" },
                DesktopChatMenuEntry("编辑替换", DesktopAppIcons.Edit, true) { confirm = "replace" },
                DesktopChatMenuEntry("保存 MP3", DesktopAppIcons.JumpBottom, true) { scope.launch { runtime.save(voice, state.selectedSession?.title ?: "聊天") } },
                DesktopChatMenuEntry("删除", DesktopAppIcons.Delete, true, true) { confirm = "delete" }
            ))) { menuAnchor = null }
        }
        confirm?.let { action ->
            val authorizedModel = remember(action, voice.id) { runtime.selectedFishModelId() }
            val modelAllowed = runCatching { DesktopFishModelPolicy.synthesis(authorizedModel) }.isSuccess
            Popup(alignment = Alignment.Center, onDismissRequest = { confirm = null }, properties = PopupProperties(focusable = true)) {
                Column(Modifier.widthIn(max = 480.dp).heightIn(max = 400.dp).background(DesktopBootstrapColors.card)
                    .border(1.dp, DesktopBootstrapColors.border).padding(12.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatusText("原录音：${voice.voice.title} · ${voice.fishModelId}")
                    if (action != "delete") DesktopFishGenerationDisclosure(authorizedModel)
                    StatusText("口播文本：${voice.effectiveSynthesisText}")
                    if (action == "replace") {
                        StatusText("成功后替换此录音并删除旧文件；失败保留原录音。标签文本由你确认。")
                        VoiceTextField("已确认的合成标签文本", tagged) { tagged = it }
                    } else StatusText(if (action == "delete") "确认仅删除这条录音？" else "新建独立录音，保留旧录音；翻译/标签可能使用所选辅助模型并计费。")
                    ActionRow {
                        StudioAction("确认${if (action == "delete") "删除" else "生成"}", enabled = action == "delete" || modelAllowed) {
                            val intent = runtime.playbackIntent()
                            scope.launch {
                                if (action == "delete") runtime.deleteVoice(voice)
                                else runtime.generate(message, voice.characterId, auxiliaryAuthorized = true,
                                    replace = voice.takeIf { action == "replace" }, editedTaggedText = tagged,
                                    additional = voice.takeIf { action == "additional" }, originGeneration = intent,
                                    authorizedFishModelId = authorizedModel)
                                confirm = null
                            }
                        }
                        StudioAction("取消", style = StudioActionStyle.GHOST) { confirm = null }
                    }
                }
            }
        }
    } }
}

@Composable
private fun VoiceTextField(label: String, text: String, change: (String) -> Unit) {
    BasicTextField(text, change, modifier = Modifier.fillMaxWidth().heightIn(max = 160.dp)
        .semantics { contentDescription = label }.border(1.dp, DesktopBootstrapColors.border).padding(8.dp),
        cursorBrush = DesktopBootstrapColors.inputCaret, textStyle = TextStyle(color = DesktopBootstrapColors.foreground))
}

@Composable
internal fun DesktopVoiceGenerationDialog(runtime: DesktopChatVoiceRuntime?, message: ChatMessage,
    state: DesktopPrimaryChatState, segment: Int?, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val authorizedModel = remember(runtime, message.id) { runtime?.selectedFishModelId().orEmpty() }
    val modelAllowed = runCatching { DesktopFishModelPolicy.synthesis(authorizedModel) }.isSuccess
    val ui = LocalDesktopVoiceUi.current
    var narrator by remember(message.id) { mutableStateOf(ui.narrator) }
    val bound = state.participatingCharacter?.characters.orEmpty().filter { it.fishAudioVoice != null }
    val targets = runtime?.generationSegments(message, state.selectedSession, state.assistantSegmentedBubblesEnabled).orEmpty()
        .filter { segment == null || it.segmentIndex == segment }
    val needsNarrator = state.participatingCharacter?.let { VoiceGenerationPolicy.requiresNarratorSelection(it, targets) } == true
    val hasTarget = state.participatingCharacter?.let { card -> targets.any { VoiceGenerationPolicy.hasResolvableTarget(card, it) } } == true
    val focus = remember { FocusRequester() }
    Popup(alignment = Alignment.Center, onDismissRequest = onClose, properties = PopupProperties(focusable = true)) {
        LaunchedEffect(Unit) { focus.requestFocus() }
        Column(Modifier.onPreviewKeyEvent { event -> if(event.key==Key.Escape && event.type==KeyEventType.KeyDown) {onClose();true} else false }
            .focusRequester(focus).focusable().widthIn(max = 520.dp).background(DesktopBootstrapColors.card).padding(16.dp)
            .verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            androidx.compose.foundation.text.BasicText("确认生成语音", style = TextStyle(color = DesktopBootstrapColors.foreground))
            StatusText(if (segment == null) "当前整条回复 · 补齐缺失片段" else "当前片段 · ${segment + 1}")
            DesktopFishGenerationDisclosure(authorizedModel)
            StatusText("翻译和标签可能使用辅助模型并计费。")
            DesktopCurrentAccountLabel(com.example.chatbar.desktop.security.DesktopAccountService.FISH)
            // Explicit selection: hidden persistent control when audiobook is off, available on demand here.
            if (needsNarrator) DesktopNarratorDropdown(state, narrator) { narrator = it; ui.narrator = it }
            StudioAction("授权并开始生成", enabled = runtime != null && state.selectedCharacter != null &&
                hasTarget && modelAllowed && (!needsNarrator || bound.any { it.id == narrator })) {
                val intent = runtime!!.playbackIntent()
                scope.launch { runtime.generate(message, narrator, segment, auxiliaryAuthorized = true, originGeneration = intent,
                    authorizedFishModelId = authorizedModel); onClose() }
            }
            StudioAction("取消", style = StudioActionStyle.GHOST, onClick = onClose)
        }
    }
}

@Composable
internal fun DesktopFishGenerationDisclosure(model: String) {
    StatusText("本次合成模型：${DesktopFishModelPolicy.label(model)}")
    StatusText(when (model) {
        FishAudioTtsModels.S3_PRO_FREE -> "免费档受公平使用限制；不会自动转用付费档。"
        FishAudioTtsModels.S2_1_PRO_FREE -> "旧档当前价格未列明；请先在设置中明确选择后再生成。"
        FishAudioTtsModels.S1 -> "此档按量付费；退役后停止请求，不自动替换模型。"
        in FishAudioTtsModels.supported -> "此 Fish 合成档按量付费。"
        else -> "模型为空或未知；请先在设置中明确选择。"
    })
}
