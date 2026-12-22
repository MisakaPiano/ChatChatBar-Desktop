@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
package com.example.chatbar.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.border
import androidx.compose.foundation.Image
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.geometry.Rect
import androidx.compose.foundation.ContextMenuArea
import androidx.compose.foundation.ContextMenuDataProvider
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.chatbar.data.local.entity.ChatMessage
import com.example.chatbar.data.local.entity.ChatSession
import com.example.chatbar.data.local.entity.MessageRole
import com.example.chatbar.domain.chat.RoleplaySegmentKind
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Image as SkiaImage

@Composable
internal fun DesktopPrimaryChatPanel(
    controller: DesktopPrimaryChatController,
    size: DesktopShellSize,
    composerLayout: DesktopComposerLayoutState,
    onOpenStudio: () -> Unit = {},
    compactNavigation: DesktopCompactChatNavigation = remember { DesktopCompactChatNavigation() },
    onEditPerson: (String, String) -> Unit = { _, _ -> },
) {
    val t = LocalDesktopUiStrings.current
    val state by controller.state.collectAsState()
    val preferences = controller.chatUi?.state?.collectAsState()?.value ?: DesktopChatUiPreferences()
    val preferenceError = controller.chatUi?.error?.collectAsState()?.value
    val peoplePreview = remember(state.selectedSession?.id) { DesktopPeoplePreviewState() }
    controller.memory?.let { DesktopMemoryPanel(it) }
    controller.saveSlots?.let { DesktopSaveSlotPanel(it) }
    androidx.compose.runtime.DisposableEffect(controller.voices, state.selectedSession?.id) {
        controller.voices?.foreground(state.selectedSession?.id)
        onDispose { controller.voices?.foreground(null) }
    }
    val tasks by controller.taskRuntime.tasks.collectAsState()
    val repairTasks by controller.taskRuntime.repairTasks.collectAsState()
    val repairStates = controller.formatRepair?.states?.collectAsState()?.value.orEmpty()
    DesktopChatSearchPanel(controller.savedBodySearch, controller::openSavedBodySearchResult)
    DesktopSessionTextSearchPanel(controller.sessionTextSearch, controller::openSavedBodySearchResult)
    val scope = rememberCoroutineScope()
    val platformClipboard = LocalClipboard.current
    val clipboard = remember(platformClipboard) { DesktopSafeClipboard(platformClipboard) }
    var browser by remember(controller) { mutableStateOf(DesktopPrimaryChatBrowserState()) }
    var autoSessionsHidden by remember { mutableStateOf(false) }
    var autoPeopleHidden by remember { mutableStateOf(false) }
    var browserForceOpen by remember { mutableStateOf(false) }
    var renameText by remember { mutableStateOf("") }
    var editingMessage by remember { mutableStateOf<ChatMessage?>(null) }
    var editingText by remember { mutableStateOf("") }
    var deletingMessage by remember { mutableStateOf<ChatMessage?>(null) }
    var editingSegment by remember(state.selectedSession?.id) { mutableStateOf<Pair<ChatMessage, DesktopPresentedSegment>?>(null) }
    var deletingSegment by remember(state.selectedSession?.id) { mutableStateOf<Pair<ChatMessage, DesktopPresentedSegment>?>(null) }
    var segmentText by remember { mutableStateOf("") }
    var diagnosticDisclosure by remember(state.selectedSession?.id) {
        mutableStateOf(DesktopDiagnosticDisclosure(state.selectedSession?.id))
    }
    var chatDebugOpen by remember(state.selectedSession?.id) { mutableStateOf(false) }
    var imageGalleryOpen by remember(state.selectedSession?.id) { mutableStateOf(false) }
    var backgroundOpen by remember { mutableStateOf(false) }
    var peopleOpen by remember(state.selectedSession?.id) { mutableStateOf(false) }
    var narrativeModeOpen by remember(state.selectedSession?.id, state.narrativeModesEnabled) { mutableStateOf(false) }
    var inspectedPersonId by remember(state.selectedSession?.id) { mutableStateOf<String?>(null) }
    var settingsTab by remember(state.selectedSession?.id) { mutableStateOf(DesktopSessionSettingsTab.BASIC) }
    var settingsWorkspace by remember(state.selectedSession?.id) { mutableStateOf(DesktopSessionWorkspaceTab.PARAMETERS) }
    var relinkOpen by remember { mutableStateOf(false) }
    var relinkCharacterId by remember { mutableStateOf<String?>(null) }
    var worldBookQuery by remember { mutableStateOf("") }
    val terminalTasks = tasks.filter { it.status != DesktopTaskStatus.RUNNING }
    val terminalSignature = terminalTasks.joinToString("|") { "${it.taskId}:${it.completedAt}" }
    LaunchedEffect(controller) { controller.chatUi?.load(); controller.refresh() }
    LaunchedEffect(state.selectedSession?.id) {
        // A greeting can be confirmed from the shell after createSession first opened its picker.
        if (state.selectedSession != null) browser = browser.closeNewChat()
    }
    LaunchedEffect(controller, state.selectedSession?.id, state.modelChoicesObservationRevision) {
        controller.observeModelChoices(state.selectedSession?.id)
    }
    LaunchedEffect(size, state.selectedSession?.id) {
        compactNavigation.onWideChatDisplayed(size, state.selectedSession?.id)
    }
    LaunchedEffect(terminalSignature) {
        terminalTasks.forEach { task -> task.sessionId?.let { controller.refreshAfterTerminalTask(it) } }
    }
    val persistedUserSignature = tasks.filter { it.kind == DesktopTaskKind.REAL_CHAT &&
        it.status == DesktopTaskStatus.RUNNING && it.persistedUserMessageId != null }
        .joinToString("|") { "${it.taskId}:${it.persistedUserMessageId}" }
    LaunchedEffect(state.selectedSession?.id, persistedUserSignature) {
        tasks.filter { it.kind == DesktopTaskKind.REAL_CHAT && it.status == DesktopTaskStatus.RUNNING &&
            it.sessionId == state.selectedSession?.id }.forEach { task ->
            task.persistedUserMessageId?.let { controller.refreshAfterPersistedUser(requireNotNull(task.sessionId), it) }
        }
    }
    val repairTerminalSignature = repairStates.entries.filter { it.value.status != DesktopRepairStatus.RUNNING }
        .joinToString("|") { "${it.key}:${it.value.status}" }
    LaunchedEffect(repairTerminalSignature) {
        repairStates.values.filter { it.status != DesktopRepairStatus.RUNNING && it.commit != null }
            .forEach { result -> result.identity?.sessionId?.let { controller.refreshAfterTerminalTask(it) } }
    }
    val running = tasks.firstOrNull {
        it.kind == DesktopTaskKind.REAL_CHAT && it.sessionId == state.selectedSession?.id && it.status == DesktopTaskStatus.RUNNING
    }
    val composer = rememberDesktopComposerInput(state.selectedSession?.id, state.composerDraft)
    composer.hasAttachments = state.pendingImages.isNotEmpty()
    val repairBusy = repairTasks.any { (id, status) -> status == DesktopRepairStatus.RUNNING &&
        controller.taskRuntime.repairIdentities.value[id]?.sessionId == state.selectedSession?.id }
    val canLaunch = state.modelUsable && !state.selectedCharacterMissing && running == null && !repairBusy
    val voiceBatches = controller.voices?.coordinator?.batches?.collectAsState()?.value.orEmpty()
    val participationAvailable = state.selectedCharacter?.editMode == com.example.chatbar.data.local.entity.CharacterEditMode.STRUCTURED
    val participationBusy = state.sessionSettingsSaving || repairBusy ||
        tasks.any { it.sessionId == state.selectedSession?.id && it.status == DesktopTaskStatus.RUNNING } ||
        voiceBatches.any { it.sessionId == state.selectedSession?.id && it.phase !in setOf(VoiceGenerationPhase.FAILED, VoiceGenerationPhase.CANCELLED) }
    val peopleActions = DesktopChatPeopleActions(state.people,
        inspect = { inspectedPersonId = it.character.id; peopleOpen = true }, edit = onEditPerson,
        previewEnabled = !peopleOpen, toggleEnabled = participationAvailable && !participationBusy,
        setEnabled = { person, enabled -> state.selectedSession?.id?.let { sessionId -> scope.launch {
            controller.setCharacterEnabled(sessionId, person.cardId, person.character.id, enabled)
        } }; Unit },
        preview = peoplePreview,
        pinned = preferences.pinnedPeople.filter { it.sessionId == state.selectedSession?.id && it.cardId == state.selectedCharacter?.id }.map { it.personId }.toSet(),
        pin = { person, pinned -> state.selectedSession?.id?.let { sessionId -> scope.launch {
            controller.chatUi?.pin(DesktopPinnedPerson(sessionId, person.cardId, person.character.id), pinned)
        } }; Unit })
    val chooseSendKey: (DesktopSendKey) -> Unit = { mode -> scope.launch { controller.chatUi?.update { it.copy(sendKey = mode) } }; Unit }
    // Workspace ownership survives either presentation closing; existing controller accepts/rejects Send.
    val send: () -> Unit = {
        scope.launch {
            if (controller.state.value.selectedSession?.id == composer.sessionId) {
                if (composer.canSend(canLaunch)) composer.send(canLaunch, controller::send)
                else composer.requestContinuation(canLaunch)
            }
        }
        Unit
    }
    val colors = DesktopBootstrapColors
    val voiceUi = remember(state.selectedSession?.id) { DesktopVoiceUiSelection() }
    LaunchedEffect(composer.expanded) { if (composer.expanded) peoplePreview.close() }

    fun selectFromBrowser(id: String, openSettings: Boolean = false) {
        scope.launch {
            suspend fun select() {
                controller.selectSession(id)
                if (compactNavigation.onSessionEntered(id, controller.state.value) && openSettings)
                    browser = browser.openSettings(id)
                browserForceOpen = false
            }
            val current = controller.state.value
            if (current.sessionSettingsDirty && current.selectedSession?.id != id)
                controller.requestSessionSettingsLeave { select() }
            else select()
        }
    }

    fun toggleWideBrowser() {
        if (autoSessionsHidden && !browserForceOpen) {
            browser = browser.copy(wideBrowserExpanded = true); browserForceOpen = true
        } else {
            browser = browser.toggleWideBrowser(); browserForceOpen = false
        }
        compactNavigation.onWideBrowserToggled(browser.wideBrowserExpanded)
    }

    BoxWithConstraints(
        Modifier.fillMaxSize().background(colors.background)
        .onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) {
            if (!peoplePreview.anchorHovered && !peoplePreview.popupHovered) peoplePreview.close()
        }.onPreviewKeyEvent {
            if (it.type == KeyEventType.KeyDown && it.key == Key.Escape && peoplePreview.personId != null) {
                peoplePreview.close(); true
            } else false
        },
    ) {
        val nextAutoSessionsHidden = DesktopAutomaticChatColumns.sessionsHidden(maxWidth.value, autoSessionsHidden)
        androidx.compose.runtime.SideEffect { autoSessionsHidden = nextAutoSessionsHidden }
        val showBrowser = if (size == DesktopShellSize.COMPACT)
            browser.browserVisible(size, compactNavigation.browserVisible(size, state.selectedSession?.id))
            else browser.wideBrowserExpanded && (!nextAutoSessionsHidden || browserForceOpen)
        Row(Modifier.fillMaxSize()) {
            if (showBrowser) {
                Column(
                    Modifier.then(if (size == DesktopShellSize.COMPACT) Modifier.fillMaxSize() else Modifier.width(280.dp))
                        .fillMaxHeight().background(colors.card).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) { PrimaryHeading(t(DesktopUiText.SESSIONS)) }
                        DesktopIconAction(t(DesktopUiText.NEW_CHAT), DesktopAppIcons.NewChat) { browser = browser.openNewChat() }
                        DesktopIconAction(t(DesktopUiText.REFRESH), DesktopAppIcons.Refresh) { scope.launch { controller.refresh() } }
                        if (size == DesktopShellSize.COMPACT && compactNavigation.enteredChat && state.selectedSession != null)
                            DesktopIconAction(t(DesktopUiText.HIDE_SESSIONS), DesktopAppIcons.Collapse) {
                                compactNavigation.returnToChat(state.selectedSession?.id)
                            }
                        if (size != DesktopShellSize.COMPACT) DesktopIconAction(t(DesktopUiText.HIDE_SESSIONS), DesktopAppIcons.Collapse) {
                            toggleWideBrowser()
                        }
                    }
                    BootstrapButton("跨会话搜索正文", secondary = true) { controller.savedBodySearch.open(state.selectedSession?.id, allSessions = true) }
                    BootstrapButton("搜索会话资料", secondary = true) { controller.sessionTextSearch.open(state.selectedSession?.id, allSessions = true) }
                    PrimaryField(t(DesktopUiText.SEARCH_SESSIONS), state.sessionQuery) { query ->
                        scope.launch { controller.searchSessions(query) }
                    }
                    state.configurationMessage?.takeIf { !state.modelUsable && state.selectedSession == null && it != "Select or create a session" }
                        ?.let { StatusText(t.status(it), colors.warning) }
                    if (state.selectedSession == null) state.error?.let { StatusText(t.status(it), colors.destructive) }
                    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (state.sessions.isEmpty()) item {
                            StatusText(t(if (state.sessionQuery.isBlank()) DesktopUiText.NO_SESSIONS
                                else DesktopUiText.NO_MATCHING_SESSIONS))
                        }
                        val pinned = state.sessions.filter { it.pinned }
                        val recent = state.sessions.filterNot { it.pinned }
                        if (pinned.isNotEmpty()) item { PrimaryHeading(t(DesktopUiText.PINNED)) }
                        items(pinned, key = { "pinned:${it.id}" }) { item ->
                            PrimarySessionRow(item, state.selectedSession?.id == item.id, controller,
                                expanded = browser.expandedSessionId == item.id,
                                preview = browser.visiblePreview(item),
                                onSelect = { selectFromBrowser(item.id) },
                                onExpand = { browser = browser.toggleSummary(item.id) },
                                onPin = { scope.launch { controller.togglePin(item.id) } },
                                onRename = { browser = browser.copy(renameSessionId = item.id); renameText = item.displayTitleOverride.orEmpty() },
                                onSettings = { selectFromBrowser(item.id, openSettings = true) },
                                onDelete = { browser = browser.copy(deleteSession = item) },
                            )
                        }
                        if (recent.isNotEmpty()) item { PrimaryHeading(t(DesktopUiText.RECENT_SESSIONS)) }
                        items(recent, key = { "recent:${it.id}" }) { item ->
                            PrimarySessionRow(item, state.selectedSession?.id == item.id, controller,
                                expanded = browser.expandedSessionId == item.id,
                                preview = browser.visiblePreview(item),
                                onSelect = { selectFromBrowser(item.id) },
                                onExpand = { browser = browser.toggleSummary(item.id) },
                                onPin = { scope.launch { controller.togglePin(item.id) } },
                                onRename = { browser = browser.copy(renameSessionId = item.id); renameText = item.displayTitleOverride.orEmpty() },
                                onSettings = { selectFromBrowser(item.id, openSettings = true) },
                                onDelete = { browser = browser.copy(deleteSession = item) },
                            )
                        }
                    }
                }
            }
            if (compactNavigation.chatVisible(size, state.selectedSession?.id)) {
                BoxWithConstraints(Modifier.weight(1f).fillMaxHeight().padding(16.dp),
                    contentAlignment = if (preferences.peopleHidden || autoPeopleHidden || state.people.isEmpty()) Alignment.TopCenter else Alignment.TopStart) {
                var railWidth by remember(preferences.peopleWidthDp) { mutableStateOf(preferences.peopleWidthDp) }
                var railHidden by remember(preferences.peopleHidden) { mutableStateOf(preferences.peopleHidden) }
                val availableWidth = maxWidth.value
                val nextAutoPeopleHidden = DesktopAutomaticChatColumns.peopleHidden(availableWidth, autoPeopleHidden)
                androidx.compose.runtime.SideEffect { autoPeopleHidden = nextAutoPeopleHidden }
                val separator = if (state.people.isNotEmpty() && !nextAutoPeopleHidden) DesktopAutomaticChatColumns.DIVIDER_DP else 0f
                val workspace = desktopChatWorkspaceLayout((availableWidth - separator).coerceAtLeast(0f),
                    state.people.isNotEmpty(), railWidth, railHidden || nextAutoPeopleHidden)
                val placement = workspace.timeline
                val collapseRail: () -> Unit = {
                    railHidden = true; peoplePreview.close()
                    scope.launch { controller.chatUi?.update { it.copy(peopleHidden = true) } }; Unit
                }
                val setAllPeople: (Boolean) -> Unit = { all -> scope.launch { controller.chatUi?.update { it.copy(allPeople = all) } }; Unit }
                val setInline: (Boolean) -> Unit = { inline -> scope.launch { controller.chatUi?.update { it.copy(inlineStatuses = inline) } }; Unit }
                val setMultipleInline: (Boolean) -> Unit = { multiple -> scope.launch { controller.chatUi?.update { it.copy(multipleInlineStatuses = multiple) } }; Unit }
                val restoreRail: () -> Unit = {
                    railHidden = false; scope.launch { controller.chatUi?.update { it.copy(peopleHidden = false) } }; Unit
                }
                val workspaceHeightDp = maxHeight.value
                LaunchedEffect(workspaceHeightDp) { composerLayout.clamp(workspaceHeightDp) }
                Row(Modifier.width((workspace.widthDp + separator).dp).fillMaxHeight()) {
                if (workspace.peopleWidthDp > 0) CompositionLocalProvider(LocalDesktopChatPeople provides peopleActions) {
                    DesktopChatPeopleRail(state.people, controller, workspace.peopleWidthDp, workspace.names,
                        preferences.inlineStatuses, preferences.allPeople, setAllPeople, collapseRail, setInline,
                        onManage = { inspectedPersonId = null; peopleOpen = true },
                        multipleInlineStatuses = preferences.multipleInlineStatuses, onMultipleInlineStatuses = setMultipleInline)
                }
                if (separator > 0) DesktopPeopleResizeHandle(workspace.peopleWidthDp,
                        onDrag = { railWidth = it.coerceIn(64f, minOf(420f, availableWidth - separator - 480f).coerceAtLeast(64f)) },
                        onEnd = { val savedWidth = railWidth; scope.launch { controller.chatUi?.update { it.copy(peopleWidthDp = savedWidth) } } },
                        onCollapse = collapseRail, collapsed = railHidden, onExpand = restoreRail,
                        onAutomatic = { railWidth = null; scope.launch { controller.chatUi?.update { it.copy(peopleWidthDp = null) } } })
                Column(Modifier.width(placement.workspaceWidthDp.dp).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val selected = state.selectedSession
                    Column(Modifier.width(placement.contentWidthDp.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        DesktopChatHeader(
                            title = state.sessions.firstOrNull { it.id == selected?.id }?.title
                                ?: selected?.let { desktopRenderedSessionTitle(it, state.selectedCharacter, state.globalPlayerName) }
                                ?: t(DesktopUiText.CHAT),
                            summary = selected?.let { desktopModelSummary(state.modelDiagnostic, t) },
                            navigation = if (size == DesktopShellSize.COMPACT || !showBrowser) ({
                                DesktopIconAction(t(DesktopUiText.SHOW_SESSIONS), DesktopAppIcons.Expand) {
                                    if (size == DesktopShellSize.COMPACT) compactNavigation.openBrowser() else toggleWideBrowser()
                                }
                            }) else null,
                        ) {
                            if (selected != null) {
                                if (state.people.isNotEmpty() && nextAutoPeopleHidden) CompositionLocalProvider(LocalDesktopChatPeople provides peopleActions) {
                                    DesktopChatPeopleHeader(state.people, controller, preferences.inlineStatuses, setInline,
                                        onManage = { inspectedPersonId = null; peopleOpen = true }, allPeople = preferences.allPeople,
                                        onAllPeople = setAllPeople, onRestore = if (availableWidth >= 720f) ({
                                            railHidden = false
                                            scope.launch { controller.chatUi?.update { it.copy(peopleHidden = false) } }; Unit
                                        }) else null, multipleInlineStatuses = preferences.multipleInlineStatuses,
                                        onMultipleInlineStatuses = setMultipleInline)
                                }
                                BootstrapButton("搜索当前对话", secondary = true) { controller.savedBodySearch.open(selected.id) }
                                BootstrapButton("图片", secondary = true) { imageGalleryOpen = true }
                                controller.saveSlots?.let { slots ->
                                    BootstrapButton("存档", secondary = true) { scope.launch {
                                        if (state.sessionSettingsDirty) controller.requestSessionSettingsLeave { slots.open(selected.id) }
                                        else slots.open(selected.id)
                                    } }
                                }
                                controller.memory?.let { memory ->
                                    BootstrapButton("记忆", secondary = true) {
                                        settingsWorkspace = DesktopSessionWorkspaceTab.MEMORY
                                        browser = browser.openSettings(selected.id)
                                        memory.open(selected.id, inSessionSettings = true)
                                    }
                                }
                                DesktopIconAction(t(DesktopUiText.MODEL_DETAILS),
                                    if (diagnosticDisclosure.expanded) DesktopAppIcons.DetailsOpen else DesktopAppIcons.DetailsClosed) {
                                    diagnosticDisclosure = diagnosticDisclosure.toggle(selected.id)
                                }
                                DesktopIconAction(t(DesktopUiText.SESSION_SETTINGS), DesktopAppIcons.Settings) {
                                    browser = browser.openSettings(selected.id)
                                }
                            }
                        }
                        if (selected != null) {
                            if (diagnosticDisclosure.select(selected.id).expanded) {
                                DesktopModelEvidence(state.modelDiagnostic, session = true)
                                BootstrapButton("调试日志", secondary = true) { chatDebugOpen = true }
                            }
                            if (state.selectedCharacterMissing) {
                                StatusText(t(DesktopUiText.ARCHIVED_READABLE), colors.warning)
                                BootstrapButton(t(DesktopUiText.RELINK_CHARACTER), secondary = true) {
                                    relinkCharacterId = null
                                    relinkOpen = true
                                }
                            }
                        }
                    }
                    if (selected == null) {
                        StatusText(t(DesktopUiText.SELECT_SESSION))
                    } else {
                        CompositionLocalProvider(LocalClipboard provides clipboard, LocalDesktopVoiceUi provides voiceUi,
                            LocalDesktopChatPeople provides peopleActions) { key(state.selectedSession?.id) {
                            Box(Modifier.weight(1f).fillMaxWidth()) {
                            DesktopChatScreenshotHost(controller, state) { PrimaryTimeline(
                                state, running, controller, clipboard, placement, Modifier.fillMaxSize(),
                                onEdit = { message -> editingMessage = message; editingText = message.displayContent },
                                onDelete = { deletingMessage = it },
                                onEditSegment = { message, segment -> editingSegment = message to segment; segmentText = segment.source!!.rawText },
                                onDeleteSegment = { message, segment -> deletingSegment = message to segment },
                                onActionChoice = { message, choice -> scope.launch {
                                    controller.actionChoiceForDraft(message, choice)?.let { text ->
                                        composer.insertChoice(text) { before, after ->
                                            controller.editComposerIfCurrent(composer.sessionId, before, after)
                                        }
                                    }
                                }; Unit },
                            ) }
                            }
                        } }
                        Column(Modifier.width(placement.contentWidthDp.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            preferenceError?.let { StatusText(it, colors.warning) }
                            if (state.modelChoicesReadFailed) {
                                StatusText(t(DesktopUiText.MODEL_CHOICES_READ_FAILED), colors.warning)
                                BootstrapButton(t(DesktopUiText.MODEL_CHOICES_RETRY)) { controller.retryModelChoices() }
                            }
                            if (clipboard.unavailable) StatusText(t(DesktopUiText.CLIPBOARD_UNAVAILABLE), colors.warning)
                            state.configurationMessage?.let { StatusText(t.status(it), colors.warning) }
                            state.error?.let { StatusText(t.status(it), colors.destructive) }
                            desktopLatestChatFailure(tasks, selected.id)
                                ?.let { StatusText(t.status(it.message), colors.destructive) }
                            tasks.firstOrNull { it.sessionId == selected.id && it.kind == DesktopTaskKind.NOVELAI && it.targetMessageId == null }?.let { imageTask ->
                                StatusText(imageTask.message)
                                if (imageTask.status == DesktopTaskStatus.RUNNING) BootstrapButton("停止图片生成") { controller.stop(imageTask.taskId) }
                            }
                            tasks.firstOrNull { it.sessionId == selected.id && it.kind == DesktopTaskKind.REAL_CHAT }
                                ?.message?.takeIf { it.contains("自动生图已跳过") || it.contains("自动生图未启动") }?.let { StatusText(it) }
                            PrimaryComposer(composer, canLaunch, running, controller, composerLayout, workspaceHeightDp,
                                preferences.sendKey, chooseSendKey, voiceUi, { narrativeModeOpen = true }, send)

                        }
                    }
                }
                }
                }
            }
        }
        if (backgroundOpen) DesktopChatBackgroundPanel(controller) { backgroundOpen = false }
        DesktopPeoplePreview(peopleActions)
        if (peopleOpen) DesktopChatPeopleDialog(state.people, inspectedPersonId,
            onSelect = { inspectedPersonId = it },
            onEdit = { card, person -> peopleOpen = false; onEditPerson(card, person) },
            onSetEnabled = peopleActions.setEnabled, toggleEnabled = peopleActions.toggleEnabled,
            participationAvailable = participationAvailable,
            pinned = peopleActions.pinned, onPin = peopleActions.pin,
            onClose = { peopleOpen = false })
        if (composer.expanded) {
            DesktopFullComposer(composer, canLaunch, state.configurationMessage, state.error,
                sendKey = preferences.sendKey, onSendKey = chooseSendKey,
                narrativeControls = { DesktopComposerNarrativeControl(state) { narrativeModeOpen = true } },
                voiceControls = { DesktopComposerVoiceControl(state, voiceUi,
                    state.selectedSession?.let { controller.voices?.effectiveAudiobook(it) } == true) },
                onDraft = controller::editComposer, onSend = send,
                onUndoChoice = { composer.undoChoiceInsertion { before, after ->
                    controller.editComposerIfCurrent(composer.sessionId, before, after)
                }; Unit },
                attachments = { DesktopPendingImageStrip(state.pendingImages, canLaunch,
                    onRemove = { scope.launch { controller.removePendingImage(it) } }, onPick = {}, showPicker = false,
                    onReorder = { id, to -> scope.launch { controller.reorderPendingImage(id, to) } }) },
                onPickImage = { scope.launch { controller.pickImage() } },
                ingressModifier = Modifier.desktopImageIngress(canLaunch, controller::imageIngressFailure) { input -> scope.launch { controller.receiveImages(input) } })
        }
        if (narrativeModeOpen && state.narrativeModesEnabled) state.selectedSession?.let { session ->
            DesktopChatNarrativeModeDialog(session.narrativeMode,
                onSelect = { mode -> scope.launch { controller.setNarrativeMode(session.id, mode) }; narrativeModeOpen = false },
                onClose = { narrativeModeOpen = false })
        }
        if (composer.continuationPending) DesktopContinuationConfirmation(
            enabled = composer.canClickSend(canLaunch) && !composer.hasAttachments && composer.input.text.isBlank(),
            onCancel = composer::cancelContinuation,
            onConfirm = { scope.launch {
                if (controller.state.value.selectedSession?.id == composer.sessionId)
                    composer.confirmContinuation(canLaunch) { controller.continueEmptyComposer(composer.sessionId) }
                else composer.cancelContinuation()
            } },
        )
        if (browser.settingsSessionId == state.selectedSession?.id && browser.settingsSessionId != null) {
            LaunchedEffect(browser.settingsSessionId, settingsWorkspace) {
                if (settingsWorkspace == DesktopSessionWorkspaceTab.MEMORY)
                    browser.settingsSessionId?.let { controller.memory?.open(it, inSessionSettings = true) }
            }
            DesktopModalSurface { Column(
                Modifier.fillMaxSize().background(colors.overlay).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    PrimaryHeading(t(DesktopUiText.SESSION_SETTINGS))
                    BootstrapButton(t(DesktopUiText.CLOSE), variant = DesktopActionVariant.GHOST) {
                        controller.memory?.requestLeave { scope.launch { controller.requestSessionSettingsLeave {
                            controller.memory?.closePanel()
                            browser = browser.copy(settingsSessionId = null)
                        } } } ?: scope.launch { controller.requestSessionSettingsLeave { browser = browser.copy(settingsSessionId = null) } }
                    }
                }
                if (state.sessionSettingsDirty) StatusText("● ${t(DesktopUiText.UNSAVED_CHANGES)}", colors.warning)
                if (state.sessionSettingsSaving) StatusText("正在保存会话设置；可继续编辑，请等待保存完成后关闭或切换", colors.warning)
                if (!state.sessionSettingsSaving) state.status?.let { StatusText(it) }
                state.error?.let { StatusText(it, colors.destructive) }
                DesktopSessionWorkspaceTabs(settingsWorkspace) { next ->
                    val change = {
                        settingsWorkspace = next
                        if (next == DesktopSessionWorkspaceTab.MEMORY) state.selectedSession?.id?.let { controller.memory?.open(it, inSessionSettings = true) }
                    }
                    controller.memory?.requestLeave(change) ?: change()
                }
                if (settingsWorkspace == DesktopSessionWorkspaceTab.PARAMETERS) DesktopSessionSettingsTabs(settingsTab) { settingsTab = it }
                if (settingsWorkspace == DesktopSessionWorkspaceTab.MEMORY) {
                    Box(Modifier.weight(1f).fillMaxWidth()) { controller.memory?.let { memory ->
                        DesktopMemoryPanel(memory, embedded = true, onJumpToSource = { sessionId, messageId ->
                            memory.requestLeave { scope.launch { controller.requestSessionSettingsLeave {
                                browser = browser.copy(settingsSessionId = null)
                                memory.closePanel()
                                controller.revealMessage(sessionId, messageId)
                            } } }
                        })
                    } }
                } else key(settingsWorkspace, settingsTab) { Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (settingsWorkspace == DesktopSessionWorkspaceTab.SAVES) {
                        PrimaryHeading("会话存档")
                        BootstrapButton("查看存档", secondary = true) { state.selectedSession?.id?.let { controller.saveSlots?.open(it) } }
                    } else DesktopSessionSettingsBody(state, controller, worldBookQuery,
                        if (settingsWorkspace == DesktopSessionWorkspaceTab.RAG) DesktopSessionSettingsTab.RAG else settingsTab,
                        { backgroundOpen = true }, onOpenStudio) { worldBookQuery = it }
                }
                }
                ActionRow {
                    BootstrapButton(t(DesktopUiText.CANCEL), variant = DesktopActionVariant.GHOST) {
                        controller.memory?.requestLeave { scope.launch { controller.requestSessionSettingsLeave {
                            controller.memory?.closePanel()
                            browser = browser.copy(settingsSessionId = null)
                        } } } ?: scope.launch { controller.requestSessionSettingsLeave { browser = browser.copy(settingsSessionId = null) } }
                    }
                    BootstrapButton(if (state.sessionSettingsSaving) "正在保存…" else t(DesktopUiText.SAVE_CHANGES),
                        enabled = !state.sessionSettingsSaving && state.sessionSettingsDirty &&
                        state.sessionReplyLengthInput.toIntOrNull()?.let { it > 0 } == true) {
                        scope.launch { controller.saveSessionSettings() }
                    }
                }
            } }
        }
        if (state.sessionSettingsLeavePrompt) {
            DesktopModalSurface { Box(Modifier.fillMaxSize().background(colors.dim).padding(24.dp), contentAlignment = androidx.compose.ui.Alignment.Center) {
                Column(Modifier.fillMaxWidth().background(colors.card, RoundedCornerShape(12.dp)).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    PrimaryHeading(t(DesktopUiText.UNSAVED_CHANGES))
                    if (state.sessionSettingsSaving) StatusText("正在保存会话设置，请稍候", colors.warning)
                    ActionRow {
                        BootstrapButton(t(DesktopUiText.SAVE_AND_LEAVE), enabled = !state.sessionSettingsSaving) {
                            scope.launch { controller.resolveSessionSettingsLeave(save = true) }
                        }
                        BootstrapButton(t(DesktopUiText.DISCARD_CHANGES), enabled = !state.sessionSettingsSaving,
                            variant = DesktopActionVariant.DESTRUCTIVE) {
                            scope.launch { controller.resolveSessionSettingsLeave(save = false) }
                        }
                        BootstrapButton(t(DesktopUiText.CONTINUE_EDITING), variant = DesktopActionVariant.GHOST) {
                            controller.continueSessionSettingsEditing()
                        }
                    }
                }
            } }
        }
        if (imageGalleryOpen) state.selectedSession?.let { session ->
            DesktopSessionImageGalleryWindow(session.id, controller) { imageGalleryOpen = false }
        }
        if (chatDebugOpen) state.selectedSession?.let { session ->
            DesktopChatDebugOverlay(controller.taskRuntime.diagnostics, session.id, onClose = { chatDebugOpen = false },
                onMemory = controller.memory?.let { memory -> ({ chatDebugOpen = false;
                    settingsWorkspace = DesktopSessionWorkspaceTab.MEMORY; browser = browser.openSettings(session.id)
                    memory.open(session.id, inSessionSettings = true) }) },
                maintenance = controller.maintenance)
        }
        browser.deleteSession?.let { item ->
            DesktopModalSurface { Box(Modifier.fillMaxSize().background(colors.dim).padding(24.dp), contentAlignment = Alignment.Center) {
                Column(Modifier.widthIn(max = 560.dp).background(colors.overlay, RoundedCornerShape(12.dp)).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    PrimaryHeading(t(DesktopUiText.DELETE_SESSION))
                    StatusText(item.title)
                    StatusText("删除此会话的消息、草稿、存档、记忆和录音；保留角色卡、世界书以及其他会话仍在使用的媒体。此操作不能从界面撤销。")
                    state.error?.let { StatusText(it, colors.destructive) }
                    var busy by remember(item.id) { mutableStateOf(false) }
                    ActionRow {
                        BootstrapButton(if (busy) "正在删除…" else t(DesktopUiText.CONFIRM_DELETE), enabled = !busy,
                            variant = DesktopActionVariant.DESTRUCTIVE) { scope.launch {
                            busy = true
                            try { if (controller.deleteSession(item)) browser = browser.copy(deleteSession = null) }
                            finally { busy = false }
                        } }
                        BootstrapButton(t(DesktopUiText.CANCEL), enabled = !busy, secondary = true) { browser = browser.copy(deleteSession = null) }
                    }
                }
            } }
        }
        if (browser.renameSessionId != null) {
            DesktopModalSurface { Column(Modifier.fillMaxSize().background(colors.overlay).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                PrimaryHeading(t(DesktopUiText.RENAME))
                PrimaryField(t(DesktopUiText.DISPLAY_TITLE), renameText) { renameText = it }
                ActionRow {
                    BootstrapButton(t(DesktopUiText.SAVE)) {
                        val id = browser.renameSessionId ?: return@BootstrapButton
                        scope.launch { controller.setDisplayTitle(id, renameText); browser = browser.copy(renameSessionId = null) }
                    }
                    BootstrapButton(t(DesktopUiText.CANCEL), secondary = true) { browser = browser.copy(renameSessionId = null) }
                }
            } }
        }
        if (browser.newChatOpen) {
            DesktopModalSurface { Column(Modifier.fillMaxSize().background(colors.overlay).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ActionRow {
                    PrimaryHeading(t(DesktopUiText.NEW_CHAT))
                    BootstrapButton(t(DesktopUiText.CLOSE), secondary = true) { browser = browser.closeNewChat() }
                }
                PrimaryField(t(DesktopUiText.SEARCH_CHARACTERS), browser.characterQuery) {
                    browser = browser.copy(characterQuery = it)
                }
                val matches = browser.filteredCharacters(state.characters)
                if (matches.isEmpty()) StatusText(t(if (state.characters.isEmpty()) DesktopUiText.NO_CHARACTERS else DesktopUiText.NO_MATCHING_CHARACTERS))
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(matches, key = DesktopPrimaryChoice::id) { character ->
                        val summary by produceState<DesktopCharacterManagementPresentation?>(null, character.id) { value = controller.characterSummary(character.id) }
                        DesktopCharacterSummaryCard(summary) {
                            scope.launch {
                                val before = controller.state.value.sessions.map { it.id }.toSet()
                                controller.createSession(character.id)
                                val selected = controller.state.value.selectedSession?.id
                                if (selected != null && selected !in before &&
                                    compactNavigation.onSessionEntered(selected, controller.state.value)) {
                                    browser = browser.closeNewChat()
                                }
                            }
                        }
                    }
                }
                state.error?.let { StatusText(t.status(it), colors.destructive) }
            } }
        }
        if (relinkOpen) {
            PrimaryModal(t(DesktopUiText.RELINK_CHARACTER)) {
                StatusText(t(DesktopUiText.RELINK_EXPLANATION))
                if (state.characters.isEmpty()) StatusText(t(DesktopUiText.RELINK_NO_CHARACTERS))
                state.characters.forEach { character ->
                    BootstrapButton(character.label, secondary = relinkCharacterId != character.id) {
                        relinkCharacterId = character.id
                    }
                }
                state.error?.let { StatusText(t.status(it), colors.destructive) }
                ActionRow {
                    BootstrapButton(t(DesktopUiText.CANCEL), secondary = true) { relinkOpen = false }
                    BootstrapButton(t(DesktopUiText.CONFIRM_RELINK), enabled = relinkCharacterId != null) {
                        val id = relinkCharacterId ?: return@BootstrapButton
                        scope.launch { if (controller.relinkArchivedSession(id)) relinkOpen = false }
                    }
                }
            }
        }
        editingSegment?.let { (message, segment) ->
            PrimaryModal(t(DesktopUiText.EDIT_SEGMENT)) {
                PrimaryField(t(DesktopUiText.SEGMENT), segmentText) { segmentText = it }
                state.error?.let { StatusText(t.status(it), colors.destructive) }
                ActionRow {
                    BootstrapButton(t(DesktopUiText.CANCEL), secondary = true) { editingSegment = null }
                    BootstrapButton(t(DesktopUiText.SAVE)) {
                        scope.launch {
                            val source = segment.source!!
                            if (controller.editMessageSegment(message.id, source.start, source.endExclusive,
                                    segmentText, message.displayContent, message)) editingSegment = null
                        }
                    }
                }
            }
        }
        deletingSegment?.let { (message, segment) ->
            PrimaryModal(t(DesktopUiText.DELETE_SEGMENT)) {
                StatusText(t(DesktopUiText.DELETE_SEGMENT_WARNING), colors.warning)
                state.error?.let { StatusText(t.status(it), colors.destructive) }
                ActionRow {
                    BootstrapButton(t(DesktopUiText.CANCEL), secondary = true) { deletingSegment = null }
                    BootstrapButton(t(DesktopUiText.DELETE_SEGMENT), variant = DesktopActionVariant.DESTRUCTIVE) {
                        scope.launch {
                            val source = segment.source!!
                            if (controller.editMessageSegment(message.id, source.start, source.endExclusive,
                                    "", message.displayContent, message)) deletingSegment = null
                        }
                    }
                }
            }
        }
        editingMessage?.let { message ->
            var retainedImages by remember(message.id) { mutableStateOf(message.images) }
            var addedImages by remember(message.id) { mutableStateOf(emptyList<DesktopPendingImage>()) }
            PrimaryModal(t(DesktopUiText.EDIT_MESSAGE)) {
                PrimaryField(t(DesktopUiText.MESSAGE), editingText) { editingText = it }
                StudioActions { retainedImages.forEach { reference -> Column {
                    DesktopOwnedImage(reference, controller.characterResources::readBytes, Modifier.size(80.dp))
                    BootstrapButton("移除此图片") { retainedImages = retainedImages - reference }
                } } }
                DesktopPendingImageStrip(addedImages, true, onRemove = { id -> addedImages = addedImages.filterNot { it.id == id } },
                    onPick = { scope.launch { controller.pickMessageEditImage()?.let { addedImages = addedImages + it } } })
                state.error?.let { StatusText(t.status(it), colors.destructive) }
                ActionRow {
                    BootstrapButton(t(DesktopUiText.CANCEL), secondary = true) { editingMessage = null }
                    BootstrapButton(t(DesktopUiText.SAVE), enabled = editingText.isNotBlank() || retainedImages.isNotEmpty() || addedImages.isNotEmpty()) {
                        scope.launch { if (controller.editMessage(message.id, editingText, retainedImages, addedImages, message)) editingMessage = null }
                    }
                }
            }
        }
        deletingMessage?.let { message ->
            val assistant = message.role == MessageRole.ASSISTANT
            val versions = com.example.chatbar.domain.chat.MessageAlternativeVersionPolicy.versions(message)
            var deleteAll by remember(message) { mutableStateOf(false) }
            PrimaryModal(if (assistant && !deleteAll) "删除当前备选" else t(DesktopUiText.DELETE_MESSAGE_CONFIRM)) {
                if (assistant && !deleteAll && versions.size > 1) {
                    DesktopDeleteAllAlternativesAction { deleteAll = true }
                }
                StatusText(if (assistant && !deleteAll) {
                    if (versions.size > 1) "只删除当前显示的备选，保留其他备选和共用图片、录音。此操作无法撤销。"
                    else "这是最后一个备选，将删除这条 AI 回复；保留前面的用户消息。此操作无法撤销。"
                } else t(DesktopUiText.DELETE_MESSAGE_WARNING), colors.warning)
                state.error?.let { StatusText(t.status(it), colors.destructive) }
                ActionRow {
                    BootstrapButton(if (assistant && deleteAll) "返回" else t(DesktopUiText.CANCEL), secondary = true) {
                        if (assistant && deleteAll) deleteAll = false else deletingMessage = null
                    }
                    BootstrapButton(t(DesktopUiText.DELETE), variant = DesktopActionVariant.DESTRUCTIVE) {
                        scope.launch {
                            val deleted = if (assistant && !deleteAll) controller.deleteAssistantAlternative(message,
                                com.example.chatbar.domain.chat.MessageAlternativeVersionPolicy.activeVersionId(message))
                            else controller.deleteMessage(message.id, message)
                            if (deleted) deletingMessage = null
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PrimaryModal(title: String, content: @Composable () -> Unit) {
    DesktopModalSurface { Column(
        Modifier.fillMaxSize().background(DesktopBootstrapColors.overlay).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PrimaryHeading(title)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)) { content() }
    } }
}

@Composable
private fun PrimarySessionRow(
    item: DesktopPrimarySessionItem,
    selected: Boolean,
    controller: DesktopPrimaryChatController,
    expanded: Boolean,
    preview: String?,
    onSelect: () -> Unit,
    onExpand: () -> Unit,
    onPin: () -> Unit,
    onRename: () -> Unit,
    onSettings: () -> Unit,
    onDelete: () -> Unit,
) {
    val t = LocalDesktopUiStrings.current
    val row = desktopSessionRowPresentation(item, selected, preview)
    val colors = DesktopBootstrapColors
    ContextMenuArea(items = {
        buildList {
        addAll(listOf(
            ContextMenuItem(t(if (item.pinned) DesktopUiText.UNPIN else DesktopUiText.PIN), onPin),
            ContextMenuItem(t(DesktopUiText.RENAME), onRename),
            ContextMenuItem(t(DesktopUiText.SESSION_SETTINGS), onSettings),
        ))
        if (controller.canDeleteSessions) add(ContextMenuItem(t(DesktopUiText.DELETE_SESSION), onDelete))
        }
    }) {
        Row(Modifier.fillMaxWidth().background(if (row.selected) colors.secondary else Color.Transparent, RoundedCornerShape(8.dp))
            .selectable(row.selected, role = Role.Tab, onClick = onSelect).padding(start = 8.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.clip(CircleShape)) { PrimaryAvatar(row.avatarReference, item.characterName ?: row.title, controller) }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                BasicText(row.title, style = TextStyle(color = colors.foreground, fontSize = 14.sp,
                    fontWeight = if (row.selected) FontWeight.SemiBold else FontWeight.Normal))
                if (row.archived) StatusText(t(DesktopUiText.ARCHIVED), colors.warning)
                if (expanded) {
                    item.characterName?.let { StatusText(it) }
                    row.preview?.let { BasicText(it, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        style = TextStyle(color = colors.mutedForeground, fontSize = 12.sp)) }
                }
            }
            if (row.pinned) Image(rememberVectorPainter(DesktopAppIcons.Pin), t(DesktopUiText.PINNED), Modifier.size(12.dp),
                colorFilter = ColorFilter.tint(colors.mutedForeground))
            DesktopIconAction(t(DesktopUiText.SESSION_SUMMARY),
                if (expanded) DesktopAppIcons.DetailsOpen else DesktopAppIcons.DetailsClosed, onClick = onExpand)
        }
    }
}

@Composable
private fun PrimaryTimeline(
    state: DesktopPrimaryChatState,
    running: DesktopTaskEntry?,
    controller: DesktopPrimaryChatController,
    clipboard: DesktopSafeClipboard,
    placement: DesktopChatNavigationLayout,
    modifier: Modifier = Modifier,
    onEdit: (ChatMessage) -> Unit,
    onDelete: (ChatMessage) -> Unit,
    onEditSegment: (ChatMessage, DesktopPresentedSegment) -> Unit,
    onDeleteSegment: (ChatMessage, DesktopPresentedSegment) -> Unit,
    onActionChoice: (ChatMessage, DesktopActionChoice) -> Unit,
) {
    val t = LocalDesktopUiStrings.current
    val scope = rememberCoroutineScope()
    val visibleMessages = desktopVisibleMessages(state.messages, running)
    val activeStreams by controller.taskRuntime.activeChatStreams.collectAsState()
    val activeStream = running?.let { activeStreams[it.taskId] }
    val repairs by controller.taskRuntime.repairTasks.collectAsState()
    val identities by controller.taskRuntime.repairIdentities.collectAsState()
    val repairStates = controller.formatRepair?.states?.collectAsState()?.value.orEmpty()
    val mapping = remember(state.messages, visibleMessages, state.hasOlderMessages, state.hasNewerMessages, running?.taskId) {
        desktopChatTimelineMapping(state, running)
    }
    val viewport = rememberDesktopChatViewport(state, mapping, controller, activeStream?.content to activeStream?.reasoningContent)
    val viewportScope = key(viewport) { rememberCoroutineScope() }
    val playbackState = controller.voices?.playback?.state?.collectAsState()?.value
    val batches = controller.voices?.coordinator?.batches?.collectAsState()?.value.orEmpty()
    val deckVisible = batches.any { it.sessionId == state.selectedSession?.id }
    val playerVisible = playbackState?.let { it.playing || it.paused } == true
    val voiceInset = (if (deckVisible || playerVisible) 48 else 8).dp
    Box(modifier.fillMaxWidth()) {
        val backgroundRevision = controller.backgroundLibrary?.revision?.collectAsState()?.value
        val preferred by produceState<String?>(null, state.selectedCharacter?.id, backgroundRevision) {
            value = state.selectedCharacter?.id?.let { runCatching { controller.backgroundLibrary?.preferred(it) }.getOrNull() }
        }
        val cardDefault by produceState(state.selectedCharacter?.chatBackground, state.selectedCharacter, backgroundRevision) {
            val card = state.selectedCharacter
            val library = controller.backgroundLibrary
            value = if (card == null) null else if (library == null) card.chatBackground else library.currentDefault(card.id, card.chatBackground)
        }
        val background = desktopEffectiveBackground(state.selectedSession?.chatBackground, preferred, cardDefault).first
        if (!background.isNullOrBlank()) DesktopOwnedImage(background, controller.characterResources::readBytes,
            Modifier.width(placement.contentWidthDp.dp).fillMaxHeight().alpha(state.backgroundOpacity), crop = true)
        LazyColumn(
            Modifier.width(placement.contentWidthDp.dp).fillMaxHeight().alpha(if (viewport.ready) 1f else 0f)
                .testTag("chat-timeline-content").border(1.dp, DesktopBootstrapColors.border, RoundedCornerShape(8.dp)).padding(8.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = voiceInset),
            state = viewport.list,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (state.hasOlderMessages) item(key = "older") {
                BootstrapButton("${t(DesktopUiText.LOAD_OLDER)} · ${state.totalMessageCount} ${t(DesktopUiText.TOTAL)}", secondary = true) {
                    viewportScope.launch { viewport.loadAdjacent(controller, older = true) }
                }
            }
            items(visibleMessages, key = ChatMessage::id) { message ->
                val sessionRepairBusy = repairs.any { (id, status) -> status == DesktopRepairStatus.RUNNING && identities[id]?.sessionId == message.sessionId }
                val targetRepair = repairs.entries.firstOrNull { (id, status) -> status == DesktopRepairStatus.RUNNING &&
                    identities[id]?.sessionId == message.sessionId && identities[id]?.messageId == message.id }?.key
                val actions = desktopMessageActions(state.messages, message, running, controller.formatRepair != null,
                    sessionRepairBusy, targetRepair != null, desktopRepairStateFor(message, repairStates)).filterNot {
                        state.hasNewerMessages && (it == DesktopMessageAction.REGENERATE || it == DesktopMessageAction.RETRY)
                    }
                val perform: (DesktopMessageAction) -> Unit = { action ->
                    when (action) {
                        DesktopMessageAction.COPY -> { scope.launch {
                            clipboard.copyText(desktopWholeMessageCopyText(message, state.selectedSession,
                                state.selectedCharacter, state.globalPlayerName))
                        }; Unit }
                        DesktopMessageAction.EDIT -> onEdit(message)
                        DesktopMessageAction.DELETE -> onDelete(message)
                        DesktopMessageAction.REGENERATE, DesktopMessageAction.RETRY ->
                            scope.launch { controller.regenerate(message.id) }
                        DesktopMessageAction.REPAIR_FORMAT -> scope.launch { controller.checkMessageFormat(message) }
                        DesktopMessageAction.RESTORE_FORMAT -> scope.launch { controller.restoreMessageFormat(message) }
                        DesktopMessageAction.REDO_FORMAT -> scope.launch { controller.redoMessageFormat(message) }
                        DesktopMessageAction.STOP_FORMAT -> { controller.stopMessageFormat(message, targetRepair); Unit }
                    }
                }
                PrimaryMessageBubble(message, state, controller, clipboard, actions, perform,
                    onEditSegment = { onEditSegment(message, it) },
                    onDeleteSegment = { onDeleteSegment(message, it) },
                    onActionChoice = { onActionChoice(message, it) })
            }
            if (state.hasNewerMessages) item(key = "newer") {
                BootstrapButton(t(DesktopUiText.LOAD_NEWER), secondary = true) { viewportScope.launch { viewport.loadAdjacent(controller, older = false) } }
            }
            if (running != null) item(key = "stream:${running.taskId}") {
                val streamingMessage = remember(running.taskId, activeStream) {
                    desktopStreamingMessage(running, activeStream)
                }
                PrimaryMessageBubble(streamingMessage, state, controller, clipboard)
            }
        }
        Column(Modifier.align(Alignment.BottomCenter).width(placement.contentWidthDp.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            DesktopVoiceDeck(controller.voices, state, controller.chatUi)
        }
        Box(Modifier.align(Alignment.TopCenter).padding(8.dp)) { DesktopChatNotifications(controller, state) }
        if (state.readingPositionError) Box(Modifier.align(Alignment.TopStart).padding(8.dp)) {
            StatusText(t(DesktopUiText.READING_POSITION_ERROR))
        }
        if (viewport.ready) {
            val groups = desktopChatNavigationGroups(viewport.canEarlier(), viewport.canLater(state.messageWindowAnchorId),
                mapping.keys.isNotEmpty() && !viewport.atBottom())
            DesktopChatNavigationGroup(groups.earlier, placement.external, !viewport.restoring,
                Modifier.align(Alignment.TopEnd).padding(top = 6.dp, end = if (placement.external) 0.dp else 8.dp)) {
                viewportScope.launch { viewport.navigate(controller, it) }
            }
            DesktopChatNavigationGroup(groups.later, placement.external, !viewport.restoring,
                Modifier.align(Alignment.BottomEnd).padding(bottom = voiceInset, end = if (placement.external) 0.dp else 8.dp)) {
                viewportScope.launch { viewport.navigate(controller, it) }
            }
        }
    }
}

@Composable
internal fun PrimaryMessageBubble(
    message: ChatMessage,
    state: DesktopPrimaryChatState,
    controller: DesktopPrimaryChatController,
    clipboard: DesktopSafeClipboard,
    actions: List<DesktopMessageAction> = emptyList(),
    onAction: (DesktopMessageAction) -> Unit = {},
    onEditSegment: (DesktopPresentedSegment) -> Unit = {},
    onDeleteSegment: (DesktopPresentedSegment) -> Unit = {},
    onActionChoice: ((DesktopActionChoice) -> Unit)? = null,
) {
    val t = LocalDesktopUiStrings.current
    val scope = rememberCoroutineScope()
    val repairStates = controller.formatRepair?.states?.collectAsState()?.value.orEmpty()
    val repairTasks by controller.taskRuntime.repairTasks.collectAsState()
    val repairIdentities by controller.taskRuntime.repairIdentities.collectAsState()
    val repairState = desktopRepairStateFor(message, repairStates)
    val targetRepair = repairTasks.entries.firstOrNull { (id, status) -> status == DesktopRepairStatus.RUNNING &&
        repairIdentities[id]?.sessionId == message.sessionId && repairIdentities[id]?.messageId == message.id }?.key
    val repairing = targetRepair != null
    val sessionRepairBusy = repairTasks.any { (id, status) -> status == DesktopRepairStatus.RUNNING &&
        repairIdentities[id]?.sessionId == message.sessionId }
    val presented = remember(
        message, state.selectedCharacter, state.selectedSession, state.globalPlayerName,
        state.assistantSegmentedBubblesEnabled, t,
        onActionChoice != null,
    ) {
        desktopPresentMessage(
            message, state.selectedCharacter, state.globalPlayerName,
            state.assistantSegmentedBubblesEnabled,
            DesktopRoleLabels(t(DesktopUiText.ASSISTANT_ROLE), t(DesktopUiText.YOU_ROLE),
                t(DesktopUiText.SYSTEM_ROLE)),
            session = state.selectedSession,
            inlineActionChoices = onActionChoice != null,
        )
    }
    val colors = DesktopBootstrapColors
    val imageOnly = desktopImageOnlyMessage(message, presented)
    val imageTaskRunning = imageOnly && controller.taskRuntime.tasks.collectAsState().value.any {
        it.sessionId == message.sessionId && it.status == DesktopTaskStatus.RUNNING
    }
    val imageOnlyMessageActions = if (imageOnly && imageTaskRunning)
        actions.filter { it == DesktopMessageAction.COPY } else actions
    val voicePlacements = rememberDesktopVoicePlacements(controller.voices, message)
    val recognizedActionChoices = remember(message) { desktopActionChoices(message) }
    val actionChoices = if (onActionChoice == null) emptyList() else recognizedActionChoices
    var messageTextWidth by remember(message) { mutableStateOf(0) }
    var menuAnchor by remember(message) { mutableStateOf<Rect?>(null) }
    var menuSegment by remember(message) { mutableStateOf<DesktopPresentedSegment?>(null) }
    var voiceRequest by remember(message) { mutableStateOf<Int?>(null) }
    var voiceRequestOpen by remember(message) { mutableStateOf(false) }
    var toolbarBounds by remember { mutableStateOf(Rect.Zero) }
    val screenshot = LocalDesktopChatScreenshot.current
    fun requestVoice(segment: Int? = null) { voiceRequest = segment; voiceRequestOpen = true }
    val mutable = DesktopMessageAction.EDIT in imageOnlyMessageActions
    val voiceTargets = controller.voices?.generationSegments(message, state.selectedSession, state.assistantSegmentedBubblesEnabled).orEmpty()
    fun canGenerate(segment: Int? = null): Boolean = state.participatingCharacter?.let { card ->
        voiceTargets.any { (segment == null || it.segmentIndex == segment) && com.example.chatbar.domain.voice.VoiceGenerationPolicy.hasResolvableTarget(card, it) }
    } == true
    val selectedSegment = menuSegment
    menuAnchor?.let { anchor ->
        fun entry(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, enabled: Boolean,
            destructive: Boolean = false, action: () -> Unit) = DesktopChatMenuEntry(label, icon, enabled, destructive, action)
        val regenerate = imageOnlyMessageActions.firstOrNull { it == DesktopMessageAction.REGENERATE || it == DesktopMessageAction.RETRY }
        val segments = selectedSegment?.takeIf { it.source != null }
        val rows = if (message.role == MessageRole.USER) listOf("消息" to listOf(
            entry("复制", DesktopAppIcons.Copy, DesktopMessageAction.COPY in imageOnlyMessageActions) { onAction(DesktopMessageAction.COPY) },
            entry("编辑", DesktopAppIcons.Edit, mutable) { onAction(DesktopMessageAction.EDIT) },
            entry("删除", DesktopAppIcons.Delete, DesktopMessageAction.DELETE in imageOnlyMessageActions, true) { onAction(DesktopMessageAction.DELETE) },
            entry("截图", DesktopAppIcons.Screenshot, screenshot != null) { screenshot?.invoke(message, null) }
        )) else listOf(
            "回复" to listOf(
                entry("重新生成", DesktopAppIcons.Refresh, regenerate != null) { regenerate?.let(onAction) },
                entry("修复格式", DesktopAppIcons.Tools, DesktopMessageAction.REPAIR_FORMAT in imageOnlyMessageActions) { onAction(DesktopMessageAction.REPAIR_FORMAT) }),
            "本段" to listOf(
                entry("复制", DesktopAppIcons.Copy, segments != null) { segments?.let { segment -> scope.launch {
                    clipboard.copyText(desktopSegmentCopyText(message, requireNotNull(segment.source), state.selectedSession, state.selectedCharacter, state.globalPlayerName)) } } },
                entry("编辑", DesktopAppIcons.Edit, segments != null && mutable) { segments?.let(onEditSegment) },
                entry("删除", DesktopAppIcons.Delete, segments != null && DesktopMessageAction.DELETE in imageOnlyMessageActions, true) { segments?.let(onDeleteSegment) },
                entry("截图", DesktopAppIcons.Screenshot, screenshot != null && selectedSegment != null) { screenshot?.invoke(message, if (presented.segmented) selectedSegment?.blockId else com.example.chatbar.domain.chat.roleplayLegacyTextBlockId(message.id)) },
                entry("生成语音", DesktopAppIcons.Voice, segments != null && message.role == MessageRole.ASSISTANT && !repairing && canGenerate(segments.index)) { requestVoice(segments?.index) }),
            "整条" to listOf(
                entry("复制", DesktopAppIcons.Copy, DesktopMessageAction.COPY in imageOnlyMessageActions) { onAction(DesktopMessageAction.COPY) },
                entry("编辑", DesktopAppIcons.Edit, mutable) { onAction(DesktopMessageAction.EDIT) },
                entry("删除", DesktopAppIcons.Delete, DesktopMessageAction.DELETE in imageOnlyMessageActions, true) { onAction(DesktopMessageAction.DELETE) },
                entry("截图", DesktopAppIcons.Screenshot, screenshot != null) { screenshot?.invoke(message, null) },
                entry("生成语音", DesktopAppIcons.Voice, message.role == MessageRole.ASSISTANT && !repairing && canGenerate()) { requestVoice() })
        )
        DesktopChatContextPopup(anchor, rows) { menuAnchor = null }
    }
    if (voiceRequestOpen) DesktopVoiceGenerationDialog(controller.voices, message, state, voiceRequest) { voiceRequestOpen = false }
    Box(Modifier.fillMaxWidth(), contentAlignment = if (message.role == MessageRole.USER) Alignment.TopEnd else Alignment.TopStart) {
    Column(
        Modifier.fillMaxWidth(if (presented.enclosingCard) .86f else 1f),
        horizontalAlignment = if (message.role == MessageRole.USER) Alignment.End else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        if (presented.showWholeMessageHeader) {
            val header: @Composable () -> Unit = {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = if (message.role == MessageRole.USER) Arrangement.End else Arrangement.spacedBy(8.dp)) {
                    val playerRole = if (message.role == MessageRole.USER)
                        com.example.chatbar.domain.chat.PlayerRolePolicy.person(state.selectedSession, state.selectedCharacter) else null
                    DesktopChatPersonTarget(playerRole?.let { role -> state.people.singleOrNull { it.character.id == role.id } }) {
                        PrimaryAvatar(
                            if (message.role == MessageRole.USER) state.globalPlayerAvatar
                            else state.selectedCharacter?.avatar.takeIf { message.role == MessageRole.ASSISTANT },
                            presented.speakerLabel,
                            controller,
                        )
                    }
                    StatusText(presented.speakerLabel)
                }
            }
            if (imageOnly) {
                var headerBounds by remember { mutableStateOf(Rect.Zero) }
                Box(Modifier.onGloballyPositioned { headerBounds = it.boundsInWindow() }
                    .onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) { event ->
                        if(event.buttons.isSecondaryPressed) { menuSegment=null;menuAnchor=headerBounds;event.changes.forEach { it.consume() } }
                    }) { header() }
            } else header()
        }
        // Header and action chrome own the message width; only content owns the bubble background.
        Column(
            Modifier.then(if (presented.enclosingCard) Modifier
                .testTag("message-content-bubble")
                .background((if (message.role == MessageRole.USER) colors.primary else colors.card).copy(alpha = .6f),
                    RoundedCornerShape(if (message.role == MessageRole.USER) 10.dp else 3.dp, 10.dp, 10.dp,
                        if (message.role == MessageRole.USER) 3.dp else 10.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp) else Modifier.fillMaxWidth()),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
        DesktopMessageImages(message, state, controller)
        presented.reasoning?.let { reasoning ->
            val expansion = remember(message.id, message.currentAlternativeIndex) {
                DesktopPresentationExpansion(presented.defaultReasoningExpanded)
            }
            DesktopChatDisclosure(t(DesktopUiText.REASONING), expansion)
            if (expansion.expanded) SelectionContainer {
                DesktopMarkdownText(reasoning, colors.mutedForeground)
            }
        }
        if (presented.segmented) DesktopVoiceRows(controller.voices, message, voicePlacements.filter { it.segmentIndex == null }, state)
        presented.segments.forEachIndexed { index, segment ->
            var segmentBounds by remember { mutableStateOf(Rect.Zero) }
            var segmentWidth by remember(message, segment.blockId) { mutableStateOf(0) }
            if (segment.text.isNotBlank()) {
            Box(Modifier.onGloballyPositioned { segmentBounds = it.boundsInWindow() }
                .onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) { event ->
                    if (event.buttons.isSecondaryPressed) {
                        menuSegment = segment; menuAnchor = segmentBounds
                        event.changes.forEach { it.consume() }
                    }
                }) {
                val speaker = segment.speaker
                val speakerName = when (speaker?.displayName) {
                    "未标注" -> t(DesktopUiText.UNLABELED_SPEAKER)
                    null -> null
                    else -> speaker.displayName.orEmpty()
                }
                DesktopRoleplaySegmentSurface(segment.kind, presented.segmented,
                    showSpeaker = index in presented.speakerHeaderIndexes, speakerName = speakerName,
                    tag = "message-segment-$index", onContentWidth = { segmentWidth = it; messageTextWidth = it }, avatar = {
                        DesktopChatPersonTarget(desktopChatPersonForSpeaker(LocalDesktopChatPeople.current?.people.orEmpty(),
                            segment.source?.speakerName), onOwnContext = { menuAnchor = null }) {
                        PrimaryAvatar(desktopPresentedAvatarReference(speaker, state.selectedCharacter),
                            speakerName ?: presented.speakerLabel, controller, 40.dp)
                        }
                    }) { textColor, textStyle ->
                    if (segment.kind == RoleplaySegmentKind.STATUS) {
                        val expansion = remember(message.id, message.currentAlternativeIndex, index,
                            segment.blockId, segment.statusDefaultExpanded, segment.text) {
                            DesktopPresentationExpansion(segment.statusDefaultExpanded)
                        }
                        val choices = actionChoices.filter { it.blockStart == segment.source?.start }
                        val actionBlock = recognizedActionChoices.any { it.blockStart == segment.source?.start }
                        DesktopChatDisclosure(if (actionBlock) t(DesktopUiText.ACTION_CHOICES) else desktopStatusDisclosureLabel(segment, t),
                            expansion, compact = true)
                        if (expansion.expanded && choices.isNotEmpty()) {
                            DesktopActionChoiceList(choices, enabled = !sessionRepairBusy) { onActionChoice?.invoke(it) }
                        } else if (expansion.expanded) SelectionContainer {
                            // Android RoleplayStatusPanel displays literal status text, not Markdown.
                            BasicText(segment.text.trim(), style = TextStyle(color = colors.foreground,
                                fontSize = 12.sp, lineHeight = 16.sp))
                        }
                    } else if (segment.text.isNotBlank()) {
                        SelectionContainer {
                            DesktopMarkdownText(segment.markdownSource, color = if (!presented.segmented && message.role == MessageRole.USER)
                                Color.White else textColor,
                                typography = DesktopChatTypography(state.chatBubbleFontScale), textStyle = textStyle)
                        }
                    }
                }
            }
            }
            if (presented.segmented) DesktopVoiceRows(controller.voices, message,
                voicePlacements.filter { it.segmentIndex != null && it.segmentIndex == segment.index }, state,
                if (segmentWidth > 0) with(LocalDensity.current) { segmentWidth.toDp().value } else null)
        }
        val foldedActionStarts = presented.segments.filter { it.kind == RoleplaySegmentKind.STATUS && it.text.isNotBlank() }
            .mapNotNull { it.source?.start }.toSet()
        actionChoices.filter { it.blockStart !in foldedActionStarts }.groupBy { it.blockStart }.forEach { (start, choices) ->
            val expansion = remember(message.id, message.currentAlternativeIndex, start) { DesktopPresentationExpansion(false) }
            DesktopChatDisclosure(t(DesktopUiText.ACTION_CHOICES), expansion, compact = true)
            if (expansion.expanded) DesktopActionChoiceList(choices, enabled = !sessionRepairBusy) { onActionChoice?.invoke(it) }
        }
        if (!presented.segmented) DesktopVoiceRows(controller.voices, message, voicePlacements, state, with(LocalDensity.current) { messageTextWidth.toDp().value })
        }
        // Actions keep their existing ownership independently of bubble presentation.
        val navigation = if (sessionRepairBusy) null else desktopAlternativeNavigation(message, state.alternativeEligibleIds)
        DesktopAssistantImageActions(message, state, controller, normalActions = actions.isNotEmpty(),
            interactionEnabled = !repairing) { imageControls ->
            if (navigation != null || actions.isNotEmpty()) Box(Modifier.fillMaxWidth().onGloballyPositioned { toolbarBounds = it.boundsInWindow() }) {
                    DesktopChatMessageToolbar(if(imageOnly) imageOnlyMessageActions else actions, onAction, imageActions = imageControls,
                        alternativeNavigation = navigation,
                        onSelectAlternative = { delta -> scope.launch { controller.selectAssistantAlternative(message.id, delta) } },
                        userMessage = message.role == MessageRole.USER,
                        onMore = { menuSegment = null; menuAnchor = toolbarBounds },
                        showVoice = message.role == MessageRole.ASSISTANT, hasVoice = voicePlacements.isNotEmpty(),
                        voiceEnabled = if (voicePlacements.isNotEmpty()) !sessionRepairBusy else !repairing && canGenerate(), onVoice = {
                            if (voicePlacements.isEmpty()) requestVoice() else {
                                val intent = controller.voices?.playbackIntent()
                                scope.launch { if (intent != null) controller.voices?.play(voicePlacements.first().voice, message, intent) }
                            }
                        })
            }
        }
        DesktopMessageFormatRepairStatus(message, repairState, repairing,
            onStop = { controller.stopMessageFormat(message, targetRepair) },
            onRestore = { scope.launch { controller.restoreMessageFormat(message) } },
            mutationEnabled = !controller.hasActiveTask(message.sessionId),
            onVerify = { scope.launch { controller.verifyMessageFormatCommit(message) } },
            onRedo = { scope.launch { controller.redoMessageFormat(message) } })
    }
    }
}

@Composable
internal fun DesktopRoleplaySegmentSurface(
    kind: RoleplaySegmentKind,
    segmented: Boolean,
    showSpeaker: Boolean,
    speakerName: String?,
    tag: String,
    onContentWidth: (Int) -> Unit = {},
    avatar: @Composable () -> Unit,
    content: @Composable (Color, TextStyle) -> Unit,
) {
    val colors = DesktopBootstrapColors
    val metrics = desktopSegmentMetrics(kind)
    val speakerSegment = segmented && (kind == RoleplaySegmentKind.DIALOGUE || kind == RoleplaySegmentKind.THOUGHT)
    val textColor = if (!segmented) colors.foreground else when (kind) {
        RoleplaySegmentKind.NARRATION -> colors.foreground.copy(alpha = .78f)
        RoleplaySegmentKind.THOUGHT -> colors.mutedForeground
        else -> colors.foreground
    }
    val style = if (segmented) TextStyle(fontSize = metrics.fontSize.sp,
        lineHeight = (metrics.fontSize + metrics.lineExtra).sp) else TextStyle(fontSize = 14.sp, lineHeight = 16.sp)
    BoxWithConstraints(if (segmented) Modifier.fillMaxWidth() else Modifier, contentAlignment =
        if (segmented && kind == RoleplaySegmentKind.NARRATION) Alignment.TopCenter else Alignment.TopStart) {
        val limit = maxWidth * if (segmented) metrics.widthFraction else 1f
        val surface: @Composable () -> Unit = {
            val background = if (!segmented && kind != RoleplaySegmentKind.STATUS) Color.Transparent else when (kind) {
                RoleplaySegmentKind.NARRATION -> Color.Transparent
                RoleplaySegmentKind.DIALOGUE -> colors.card.copy(alpha = .72f)
                RoleplaySegmentKind.THOUGHT -> colors.muted.copy(alpha = .56f)
                RoleplaySegmentKind.STATUS -> colors.muted.copy(alpha = .72f)
            }
            val decorated = segmented || kind == RoleplaySegmentKind.STATUS
            Column(Modifier.then(if (segmented && kind == RoleplaySegmentKind.NARRATION) Modifier.width(limit)
                else Modifier.widthIn(max = limit)).onSizeChanged { onContentWidth(it.width) }.testTag(tag)
                .background(background, RoundedCornerShape(metrics.topStartRadius.dp,
                    if (speakerSegment) 10.dp else 12.dp, if (speakerSegment) 10.dp else 12.dp,
                    if (speakerSegment) 10.dp else 12.dp))
                .then(if (decorated) Modifier.padding(horizontal = if (kind == RoleplaySegmentKind.STATUS) 8.dp else metrics.horizontalPadding.dp,
                    vertical = if (kind == RoleplaySegmentKind.STATUS) 2.dp else metrics.verticalPadding.dp) else Modifier),
                verticalArrangement = Arrangement.spacedBy(5.dp)) { content(textColor, style) }
        }
        if (speakerSegment) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (showSpeaker) Box(Modifier.size(40.dp).testTag("$tag-avatar")) { avatar() }
            else Spacer(Modifier.width(40.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                if (showSpeaker && speakerName != null) BasicText(speakerName, Modifier.testTag("$tag-speaker"),
                    style = TextStyle(color = colors.mutedForeground, fontSize = 12.sp))
                surface()
            }
        } else surface()
    }
}

internal fun desktopImageOnlyMessage(message: ChatMessage, presented: DesktopPresentedMessage): Boolean =
    message.images.any { !it.startsWith(com.example.chatbar.domain.chat.OMITTED_SAVE_SLOT_IMAGE_PREFIX) } &&
        presented.copyText.isBlank() && presented.reasoning.isNullOrBlank()

@Composable
internal fun PrimaryAvatar(reference: String?, fallbackName: String, controller: DesktopPrimaryChatController, size: Dp = 30.dp) {
    val bitmap by produceState<ImageBitmap?>(initialValue = null, reference, controller) {
        value = reference?.let { ref ->
            withContext(Dispatchers.IO) {
                runCatching {
                    SkiaImage.makeFromEncoded(controller.characterResources.readBytes(ref)).toComposeImageBitmap()
                }.getOrNull()
            }
        }
    }
    val loaded = bitmap
    if (loaded != null) {
        Image(loaded, fallbackName, Modifier.size(size).clip(CircleShape), contentScale = ContentScale.Crop)
    } else {
        Box(
            Modifier.size(size).background(DesktopBootstrapColors.muted, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(fallbackName.trim().take(1).ifBlank { "?" },
                style = TextStyle(color = DesktopBootstrapColors.foreground, fontSize = 13.sp))
        }
    }
}

@Composable
private fun PrimaryComposer(
    composer: DesktopComposerInput,
    canLaunch: Boolean,
    running: DesktopTaskEntry?,
    controller: DesktopPrimaryChatController,
    layout: DesktopComposerLayoutState,
    workspaceHeightDp: Float,
    sendKey: DesktopSendKey,
    onSendKey: (DesktopSendKey) -> Unit,
    voiceUi: DesktopVoiceUiSelection,
    onNarrativeMode: () -> Unit,
    onSend: () -> Unit,
) {
    val t = LocalDesktopUiStrings.current
    val performAction: () -> Unit = {
        if (running != null) controller.stop(running.taskId) else onSend()
    }
    val height = DesktopComposerHeightPolicy.clamp(layout.heightDp, workspaceHeightDp)
    DesktopComposerResizeHandle { deltaYDp -> layout.drag(deltaYDp, workspaceHeightDp) }
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxWidth().desktopImageIngress(running == null, controller::imageIngressFailure) { input -> scope.launch { controller.receiveImages(input) } }.border(1.dp, DesktopBootstrapColors.border, RoundedCornerShape(8.dp)).background(DesktopBootstrapColors.input, RoundedCornerShape(8.dp))) {
        DesktopPendingImageStrip(state.pendingImages, running == null,
            onRemove = { scope.launch { controller.removePendingImage(it) } }, onPick = { scope.launch { controller.pickImage() } }, showPicker = false,
            onReorder = { id, to -> scope.launch { controller.reorderPendingImage(id, to) } })
    BoxWithConstraints(Modifier.fillMaxWidth().height(height.dp)) {
    val compact = maxWidth < 480.dp || height < 88f
    val widthDp = maxWidth.value
    val actions: @Composable () -> Unit = {
        DesktopComposerNarrativeControl(state, onNarrativeMode)
        DesktopChatAttachmentAction(running == null, targetDp = 36) { scope.launch { controller.pickImage() } }
        DesktopChatIconAction(t(DesktopUiText.EXPAND_COMPOSER), DesktopAppIcons.ExpandComposer,
            enabled = canLaunch, targetDp = 36) { composer.open(canLaunch) }
        DesktopComposerSendAction(running, composer.canClickSend(canLaunch), compact, sendKey, onSendKey, performAction)
    }
    val audiobook = state.selectedSession?.let { controller.voices?.effectiveAudiobook(it) } == true
    if (height < 88f) Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
        DesktopComposerTextField(composer, false, canLaunch, controller::editComposer, onSend,
            Modifier.weight(1f).fillMaxHeight().padding(8.dp), sendKey = sendKey, verticallyCentered = true)
        DesktopComposerVoiceControl(state, voiceUi, audiobook, widthDp)
        actions()
    } else Column(Modifier.fillMaxSize()) {
        DesktopComposerTextField(composer, false, canLaunch, controller::editComposer, onSend,
            Modifier.weight(1f).fillMaxWidth().padding(10.dp), sendKey = sendKey)
        Row(Modifier.fillMaxWidth().height(40.dp), verticalAlignment = Alignment.CenterVertically) {
            DesktopComposerVoiceControl(state, voiceUi, audiobook, widthDp)
            Spacer(Modifier.weight(1f)); actions()
        }
    }
    }
    DesktopChoiceUndo(composer) { composer.undoChoiceInsertion { before, after ->
        controller.editComposerIfCurrent(composer.sessionId, before, after)
    } }
    }
    running?.let { StatusText("${t(DesktopUiText.TASK)}: ${t.status(it.message)}") }
}

@Composable
internal fun DesktopSessionSettingsBody(
    state: DesktopPrimaryChatState,
    controller: DesktopPrimaryChatController,
    worldBookQuery: String,
    tab: DesktopSessionSettingsTab,
    onBackgroundLibrary: () -> Unit,
    onOpenStudio: () -> Unit,
    onWorldBookQuery: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val t = LocalDesktopUiStrings.current
    val session = state.selectedSession
    if (session == null) {
        StatusText(t(DesktopUiText.SELECT_SESSION))
        return
    }
    val draft = state.sessionSettingsDraft ?: return
    if (tab == DesktopSessionSettingsTab.BASIC) {
    if (state.selectedCharacter?.editMode == com.example.chatbar.data.local.entity.CharacterEditMode.STRUCTURED) {
        StudioToggle("退场后自动暂停人物条目注入", draft.desktopAutoPauseAbsentPeople) {
            // Runtime participation may have changed since this draft opened. Only edit the
            // option; the repository clears automatic reasons on the freshly merged session.
            controller.editSessionSettings { it.copy(desktopAutoPauseAbsentPeople = !it.desktopAutoPauseAbsentPeople) }
        }
        StatusText("默认关闭。新回复完成后，连续两轮没有头像发言且未出现在结尾状态的人物退出驻场；开启后同时暂停其条目。重新出场会恢复会话开关，卡内关闭始终优先。不会额外注入状态或调用 AI。")
    }
    PrimaryChoiceField(t(DesktopUiText.CHAT_MODEL), draft.modelId, state.modelChoices,
        inheritedLabel = "${t(DesktopUiText.INHERIT_GLOBAL_CHAT_MODEL)} · ${state.effectiveModels.chat?.name ?: t(DesktopUiText.NOT_CONFIGURED)}") { id ->
        controller.editSessionSettings { it.copy(modelId = id) }
    }
    PrimaryField(t(DesktopUiText.REPLY_LENGTH), state.sessionReplyLengthInput) { value ->
        controller.editSessionReplyLengthInput(value)
    }
    if (state.sessionReplyLengthInput.toIntOrNull()?.let { it > 0 } != true) {
        StatusText(t(DesktopUiText.REPLY_LENGTH_POSITIVE), DesktopBootstrapColors.warning)
    }
    PrimaryField(t(DesktopUiText.REPLY_LANGUAGE), draft.replyLanguage.orEmpty()) { value ->
        controller.editSessionSettings { it.copy(replyLanguage = value.takeIf(String::isNotBlank)) }
    }
    PrimaryField(t(DesktopUiText.SUPPLEMENTARY_SETTING), draft.supplementarySetting.orEmpty()) { value ->
        controller.editSessionSettings { it.copy(supplementarySetting = value.takeIf(String::isNotBlank)) }
    }
    PrimaryField(t(DesktopUiText.PLAYER_NAME_OVERRIDE), draft.playerName.orEmpty()) { value ->
        controller.editSessionSettings { it.copy(playerName = value.takeIf(String::isNotBlank)) }
    }
    StatusText(if (draft.desktopPlayerAvatar == null) "玩家头像：跟随全局" else "玩家头像：本会话单独设置")
    val playerImageScope = rememberCoroutineScope()
    var pendingPlayerAvatar by remember(session?.id) { mutableStateOf<Pair<String, ByteArray>?>(null) }
    pendingPlayerAvatar?.let { (sessionId, original) ->
        DesktopImageWorkspace(original, "会话玩家头像 · 缩放与定位", { pendingPlayerAvatar = null }, allowAnimationFrame = true) { edited ->
            controller.chooseSessionPlayerAvatar(editedBytes = edited, expectedSessionId = sessionId)
            if (controller.state.value.error == null) pendingPlayerAvatar = null
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PrimaryAvatar(draft.desktopPlayerAvatar ?: state.defaultPlayerAvatar, state.globalPlayerName ?: "你", controller, 40.dp)
        BootstrapButton("选择会话头像", secondary = true) { playerImageScope.launch { pendingPlayerAvatar = controller.prepareSessionPlayerAvatar() } }
        BootstrapButton("恢复跟随全局", secondary = true, enabled = draft.desktopPlayerAvatar != null) {
            playerImageScope.launch { controller.chooseSessionPlayerAvatar(followGlobal = true) }
        }
    }
    StatusText("头像立即保存；姓名、设定和角色关联使用本页的保存按钮。")
    StatusText("头像用于界面显示；玩家姓名会用于对话称呼和变量替换，并随请求发送给模型。")
    val roleCard = state.selectedCharacter
    if (roleCard != null) {
        val role = draft.desktopPlayerRole
        val people = roleCard.characters.filter { person -> roleCard.characters.count { it.id == person.id } == 1 }
        SearchableChoice("我扮演的角色", listOf<String?>(null) + people.map { it.id }, role?.takeIf { it.cardId == roleCard.id }?.personId,
            { id -> people.firstOrNull { it.id == id }?.name ?: if (id == null) "不关联角色" else "原关联已不可用" }) { id ->
            controller.editSessionSettings { it.copy(desktopPlayerRole = id?.let {
                com.example.chatbar.data.local.entity.SessionPlayerRole(roleCard.id, it) }) }
        }
        if (role != null) {
            if (com.example.chatbar.domain.chat.PlayerRolePolicy.person(draft, roleCard) == null)
                StatusText("原关联角色已不可用，请重新选择；不会按同名自动换绑。", DesktopBootstrapColors.warning)
            StudioSwitch("姓名跟随角色", role.followName) { controller.editSessionSettings {
                it.copy(desktopPlayerRole = it.desktopPlayerRole?.copy(followName = !role.followName)) } }
            StudioSwitch("头像跟随角色", role.followAvatar) { controller.editSessionSettings {
                it.copy(desktopPlayerRole = it.desktopPlayerRole?.copy(followAvatar = !role.followAvatar)) } }
            StatusText("跟随角色时优先使用角色姓名／头像；关闭跟随后恢复会话覆盖或全局默认。")
            StatusText("关联后，点击自己的头像可查看该角色的状态。不会额外注入状态或改变人物开关。")
        } else StatusText("只有手动关联才共享状态；姓名相同不会自动关联。")
    }
    StatusText("玩家设定优先使用本会话非空内容，留空则跟随全局。关联角色不会自动复制其人物设定，也不会额外注入状态栏。")
    PrimaryField(t(DesktopUiText.PLAYER_SETTING_OVERRIDE), draft.playerSetting.orEmpty()) { value ->
        controller.editSessionSettings { it.copy(playerSetting = value.takeIf(String::isNotBlank)) }
    }
    }
    if (tab == DesktopSessionSettingsTab.VOICE) {
        controller.chatUi?.let { DesktopSessionContinuousPlaybackSetting(it, draft.id) }
        DesktopFishSessionSettings(draft, controller::editSessionSettings)
    }
    if (tab == DesktopSessionSettingsTab.IMAGES) {
    val imageScope = rememberCoroutineScope()
    StatusText("会话背景（立即保存；清除后使用 Desktop 首选或角色卡背景）")
    ActionRow {
        BootstrapButton("选择背景") { imageScope.launch { controller.chooseSessionBackground() } }
        BootstrapButton("清除会话覆盖", secondary = true) { imageScope.launch { controller.chooseSessionBackground(clear = true) } }
    }
    DesktopImageSlider("背景透明度（全局）", state.backgroundOpacity) { value ->
        imageScope.launch { controller.setBackgroundOpacity(value) }
    }
    StudioAction("角色卡背景图库", onClick = onBackgroundLibrary)
    StudioAction("打开 Studio", onClick = onOpenStudio)
    PrimaryHeading("NovelAI 图片设置")
    PrimaryChoiceField("Prompt 设计模型", draft.imageModelId, state.modelChoices,
        inheritedLabel = state.effectiveModels.inheritedImageLabel(t)) { id ->
        controller.editSessionSettings { it.copy(imageModelId = id) }
    }
    if (draft.imageModelId == null) state.effectiveModels.unavailableImageOverride(t)?.let {
        StatusText(it, DesktopBootstrapColors.warning)
    }
    else if (state.modelChoices.none { it.id == draft.imageModelId }) {
        StatusText("${t(DesktopUiText.CURRENT_EFFECTIVE)} · ${state.effectiveModels.image?.name ?: t(DesktopUiText.NOT_CONFIGURED)}", DesktopBootstrapColors.warning)
    }
    val imageModels = com.example.chatbar.domain.image.NovelAiImageModel.entries
    PrimaryChoiceField("NovelAI 模型（空值跟随角色卡/全局）", draft.novelAiImageModel?.name,
        imageModels.map { DesktopPrimaryChoice(it.name, it.displayName) }) { id ->
        controller.editSessionSettings { it.copy(novelAiImageModel = imageModels.firstOrNull { model -> model.name == id }) }
    }
    PrimaryField("本会话图片 Prompt 要求", draft.imagePromptPreference) { value ->
        controller.editSessionSettings { it.copy(imagePromptPreference = value) }
    }
    BootstrapButton(if (draft.novelAiNaturalLanguageMode) "V5 自然语言模式：已开启" else "V5 自然语言模式：已关闭", secondary = true) {
        controller.editSessionSettings { it.copy(novelAiNaturalLanguageMode = !it.novelAiNaturalLanguageMode) }
    }
    StatusText("自然语言偏好仅在实际生图模型为 V5 时生效；V4.5 保留偏好但暂停使用。")
    StudioSwitch("自动聊天图片", draft.automaticImageGenerationEnabled) {
        controller.editSessionSettings { it.copy(automaticImageGenerationEnabled = !it.automaticImageGenerationEnabled) }
    }
    DesktopSessionImageBatchSettings(draft.imageBatchPreferences) { preferences ->
        controller.editSessionSettings { it.copy(imageBatchPreferences = preferences) }
    }
    }
    if (tab == DesktopSessionSettingsTab.RAG) {
    controller.rag?.let { rag -> state.selectedSession?.id?.let { sessionId ->
        val progress by rag.progress.collectAsState()
        val history = progress[rag.historyKey(sessionId)]
        var confirmIndex by remember(sessionId) { mutableStateOf(false) }
        PrimaryHeading("历史对话检索")
        StatusText("为已离开当前上下文的原始对话建立检索索引，与长期记忆摘要独立。")
        history?.let { StatusText(it.message) }
        ActionRow {
            if (history?.running == true) BootstrapButton("取消索引", secondary = true) { rag.cancelHistory(sessionId) }
            else BootstrapButton("更新历史索引…", secondary = true) { confirmIndex = true }
        }
        if (confirmIndex) {
            StatusText("向量模型会收到本会话的历史文本，可能产生费用；已有且有效的索引不会重复请求。")
            ActionRow {
                BootstrapButton("取消", secondary = true) { confirmIndex = false }
                BootstrapButton("开始索引") { confirmIndex = false; rag.startHistory(sessionId) }
            }
        }
    } }
    }
    if (tab == DesktopSessionSettingsTab.CONTEXT) {
    PrimaryChoiceField(t(DesktopUiText.FORMAT_CARD), draft.formatCardId, state.formatChoices) { id ->
        controller.editSessionSettings { it.copy(formatCardId = id) }
    }
    PrimaryHeading(t(DesktopUiText.SESSION_WORLD_BOOKS))
    StatusText(t(DesktopUiText.WORLD_BOOK_INHERITED_NOTE))
    PrimaryField(t(DesktopUiText.SEARCH_WORLD_BOOKS), worldBookQuery, onWorldBookQuery)
    val inheritedIds = state.selectedCharacter?.worldBookIds.orEmpty()
    val availableIds = state.worldBookChoices.mapTo(mutableSetOf(), DesktopPrimaryChoice::id)
    state.worldBookChoices.filter { it.label.contains(worldBookQuery.trim(), ignoreCase = true) }
        .forEach { book ->
            val inherited = book.id in inheritedIds
            val extra = book.id in draft.extraWorldBookIds
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                StatusText("${book.label}${if (inherited) " · ${t(DesktopUiText.CHARACTER_INHERITED)}" else ""}")
                BootstrapButton(t(if (inherited || extra) DesktopUiText.SELECTED else DesktopUiText.ADD),
                    secondary = true, enabled = !inherited) {
                    controller.editSessionSettings { current ->
                        current.copy(extraWorldBookIds = if (extra) current.extraWorldBookIds - book.id
                            else (current.extraWorldBookIds + book.id).distinct())
                    }
                }
            }
        }
    inheritedIds.filterNot(availableIds::contains).forEach { id ->
        StatusText("${t(DesktopUiText.INHERITED_WORLD_BOOK_UNAVAILABLE)}: $id", DesktopBootstrapColors.warning)
    }
    draft.extraWorldBookIds.filterNot(availableIds::contains).forEach { id ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            StatusText("${t(DesktopUiText.EXTRA_WORLD_BOOK_UNAVAILABLE)}: $id", DesktopBootstrapColors.warning)
            BootstrapButton(t(DesktopUiText.REMOVE), secondary = true) {
                controller.editSessionSettings { current ->
                    current.copy(extraWorldBookIds = current.extraWorldBookIds - id)
                }
            }
        }
    }
    }
    if (tab == DesktopSessionSettingsTab.ADVANCED) StatusText("当前没有额外的低频会话设置。图片与上下文配置在对应 tab 中。")
}

@Composable
private fun PrimaryChoiceField(
    label: String,
    selectedId: String?,
    choices: List<DesktopPrimaryChoice>,
    inheritedLabel: String? = null,
    onSelect: (String?) -> Unit,
) {
    val t = LocalDesktopUiStrings.current
    if (selectedId != null && choices.none { it.id == selectedId }) StatusText("$label · ${t(DesktopUiText.UNAVAILABLE)}: $selectedId", DesktopBootstrapColors.warning)
    val options = listOf<String?>(null) + choices.map { it.id } +
        listOfNotNull(selectedId?.takeUnless { id -> choices.any { it.id == id } })
    SearchableChoice(label, options, selectedId,
        { id -> if (id == null) inheritedLabel ?: t(DesktopUiText.FOLLOW_DEFAULT)
            else choices.firstOrNull { it.id == id }?.label ?: "${t(DesktopUiText.UNAVAILABLE)} · $id" }, onSelect)

}

@Composable
private fun PrimaryField(label: String, value: String, onChange: (String) -> Unit) {
    StatusText(label)
    BasicTextField(
        value = value,
        onValueChange = onChange,
        modifier = Modifier.fillMaxWidth().border(1.dp, DesktopBootstrapColors.border, RoundedCornerShape(8.dp))
            .background(DesktopBootstrapColors.input, RoundedCornerShape(8.dp)).padding(8.dp),
        cursorBrush = DesktopBootstrapColors.inputCaret, textStyle = TextStyle(color = DesktopBootstrapColors.foreground, fontSize = 14.sp),
    )
}

@Composable
private fun PrimaryHeading(text: String) {
    BasicText(text, style = TextStyle(color = DesktopBootstrapColors.foreground, fontSize = 17.sp, fontWeight = FontWeight.SemiBold))
}
