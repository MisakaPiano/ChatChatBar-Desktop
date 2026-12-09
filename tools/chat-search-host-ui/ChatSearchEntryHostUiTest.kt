package com.example.chatbar.validation

import android.app.Application
import android.os.Looper
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.activity.ComponentActivity
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.example.chatbar.ChatBarApp
import com.example.chatbar.ChatRoute
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.*
import com.example.chatbar.ui.chat.ChatScreen
import com.example.chatbar.ui.chat.ChatViewModel
import com.example.chatbar.ui.home.HomeScreen
import com.example.chatbar.ui.home.HomeViewModel
import com.example.chatbar.ui.kit.ChatBarTheme
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TestName
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowToast
import kotlinx.serialization.json.*
import java.io.File
import java.security.MessageDigest

/** Host UI only: real production screens/VM/storage with synthetic local data, no device or API. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w411dp-h891dp", application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatSearchEntryHostUiTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val method = TestName()
    private lateinit var app: ChatBarApp
    private lateinit var files: File
    private val vms = mutableListOf<ChatViewModel>()
    private var home: HomeViewModel? = null
    private val draft = "unsent exact draft\n  tail "
    private val ancient = "Ancient needle for search"
    private val beacon = "Second beacon for search"
    private val proofDir get() = File(System.getProperty("user.dir"), "build/search-ui-evidence").also { it.mkdirs() }

    private fun note(text: String) { File(proofDir, method.methodName + ".events").appendText(text + "\n") }
    private fun hierarchy(label: String) { File(proofDir, method.methodName + "-" + label + ".txt")
        .writeText(rule.onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes().mapIndexed { i, _ ->
            rule.onAllNodes(isRoot(), useUnmergedTree = true)[i].printToString()
        }.joinToString("\n")) }
    private fun digest(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    @Before fun prepare() {
        note("stage=synthetic-application-setup; sdk=28; graphics=native; not-emulator")
        val base = ApplicationProvider.getApplicationContext<Application>()
        app = ChatBarApp()
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java).apply { isAccessible = true }.invoke(app, base)
        ChatBarApp::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, app)
        // No onCreate/bootstrap, no community readiness: only the real dependency constructors.
        rule.runOnUiThread {
            ChatBarApp::class.java.getDeclaredMethod("initializeDependencies").apply { isAccessible = true }.invoke(app)
        }
        files = app.filesDir
        runBlocking {
            app.settingsRepository.saveAppSettings(AppSettings(defaultModelId = "offline-model"))
            app.jsonFileStorage.saveEntity("model_configs", "offline-model",
                ModelConfig("offline-model", "Synthetic offline", "https://synthetic.invalid/v1", "", "offline-model", createdAt = 1), ModelConfig.serializer())
            app.jsonFileStorage.saveEntity("character_cards", "card", CharacterCard("card", "Synthetic card",
                greeting = "Synthetic greeting", editMode = CharacterEditMode.FREEFORM,
                freeformCharacterText = "Synthetic local fixture", createdAt = 1, updatedAt = 1), CharacterCard.serializer())
            for (id in listOf("s", "other")) app.jsonFileStorage.saveEntity("chat_sessions", id,
                ChatSession.create("card", if (id == "s") "Neutral session" else "Other session").copy(id = id, modelId = "offline-model"), ChatSession.serializer())
            repeat(330) { i ->
                val body = when (i) { 0 -> ancient; 5 -> beacon; else -> "Ordinary line $i" }
                app.jsonFileStorage.saveEntity("chat_messages", "s_m$i", ChatMessage("m$i", "s", if (i % 2 == 0) MessageRole.USER else MessageRole.ASSISTANT, body,
                    sourceTurnId = "turn-${i / 2}", sourceTurnOrder = (i / 2).toLong(), timelineTurn = (i / 2).toLong(),
                    createdAt = i.toLong() + 1, updatedAt = i.toLong() + 1), ChatMessage.serializer())
            }
            app.jsonFileStorage.saveEntity("chat_messages", "other_only", ChatMessage("only", "other", MessageRole.ASSISTANT,
                "OtherOnly secret", sourceTurnId = "other-turn", sourceTurnOrder = 0, timelineTurn = 0, createdAt = 999, updatedAt = 999), ChatMessage.serializer())
            app.chatRepository.initialize()
            app.chatRepository.updateSessionDraft("s", draft)
            app.chatRepository.updateSessionDraft("other", "other unsent draft")
            app.chatRepository.updateScrollPosition(ChatScrollPosition("s", "m150", scrollOffset = 13, capturedAt = 1))
        }
        note("stage=fixture-ready; messages=330; logicalTurns=165; API requests=none requested; community readiness remains false")
    }

    @After fun stop() {
        vms.forEach { it.viewModelScope.cancel() }
        home?.viewModelScope?.cancel()
        if (::app.isInitialized) { app.applicationScope.cancel(); runCatching { app.voicePlaybackController.stop() } }
    }

    private fun newChat(): ChatViewModel = rule.runOnUiThread { ChatViewModel("s").also { vms.add(it) } }
    private fun showChat(): ChatViewModel {
        val vm = newChat()
        rule.setContent { ChatBarTheme { ChatScreen("s", onBack = {}, viewModel = vm) } }
        awaitVm { vm.initialMessageLoadCompleted.value && vm.messages.value.isNotEmpty() }
        rule.waitForIdle()
        return vm
    }
    private fun awaitVm(condition: () -> Boolean) {
        rule.waitUntil(15_000) {
            // A pure StateFlow predicate does not drive the paused Android Main looper.
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
    }
    private fun query(value: String) {
        rule.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextReplacement(value)
    }
    private fun waitText(value: String) {
        rule.waitUntil(15_000) { rule.onAllNodesWithText(value, substring = true).fetchSemanticsNodes().isNotEmpty() }
    }
    private fun select(value: String) {
        rule.onNode(hasText(value) and hasAnyAncestor(isDialog())).performClick()
    }
    private fun searchHere(value: String) {
        rule.onNodeWithContentDescription("搜索此会话").performClick(); query(value); waitText("找到 1 条")
    }
    private fun confirmDraft() = runBlocking {
        assertEquals(draft, app.chatRepository.getSessionDraft("s"))
        assertEquals("other unsent draft", app.chatRepository.getSessionDraft("other"))
    }

    @Test fun homeMagnifierFindsOldBodyAndRoutesIntoTheActualChatScreen() {
        val original = File(files, "entities/chat_messages/s_m0.json")
        val before = digest(original)
        File(proofDir, method.methodName + "-message-before.json").writeBytes(original.readBytes())
        val homeVm = rule.runOnUiThread { HomeViewModel().also { home = it } }
        var chat: ChatViewModel? = null
        rule.setContent {
            var route by remember { mutableStateOf<ChatRoute?>(null) }
            ChatBarTheme {
                val current = route
                if (current == null) HomeScreen(onNavigate = { route = it as? ChatRoute }, viewModel = homeVm)
                else {
                    val vm = remember(current.sessionId) { ChatViewModel(current.sessionId).also { vms.add(it); chat = it } }
                    ChatScreen(current.sessionId, onBack = { route = null }, viewModel = vm, initialMessageId = current.messageId)
                }
            }
        }
        rule.onNodeWithContentDescription("搜索会话与消息").performClick()
        query("Ancient needle"); waitText("找到 1 条"); hierarchy("global-result")
        select(ancient); waitText(ancient)
        rule.onNodeWithText(ancient, substring = true).assertIsDisplayed()
        assertTrue(checkNotNull(chat).messages.value.any { it.id == "m0" })
        confirmDraft()
        File(proofDir, method.methodName + "-message-after.json").writeBytes(original.readBytes())
        assertEquals(before, digest(original))
        hierarchy("located-old-message"); note("PASS real HomeScreen magnifier -> Dialog -> ChatRoute arguments -> real ChatScreen old-window target; draft/body preserved")
    }

    @Test fun inChatMagnifierScopesSearchAndCanLocateTheSameResultAgain() {
        val vm = showChat()
        assertFalse(vm.messages.value.any { it.id == "m0" })
        assertFalse(vm.isModelUsable.value)
        rule.onNodeWithText("Ordinary line 150", substring = true).assertIsDisplayed()
        note("ordinary stored viewport m150/13 loaded before searching; no usable model")
        searchHere("Ancient needle"); select(ancient); waitText(ancient)
        rule.onNodeWithText(ancient, substring = true).assertIsDisplayed(); confirmDraft()
        rule.onAllNodes(hasScrollAction()).onFirst().performScrollToIndex(15)
        searchHere("Ancient needle"); select(ancient); waitText(ancient)
        rule.onNodeWithText(ancient, substring = true).assertIsDisplayed()
        rule.onNodeWithContentDescription("搜索此会话").performClick(); query("OtherOnly"); waitText("找到 0 条")
        rule.onNodeWithText("关闭").performClick(); confirmDraft(); hierarchy("scoped-and-closed")
        note("PASS actual in-chat entry, old target, repeated target, scope isolation, close; draft preserved")
    }

    @Test fun overlappingJumpsWithStreamingAndInsetsKeepNewTargetAndResumePaging() {
        val vm = showChat()
        val gate = ChatViewModel::class.java.getDeclaredField("messagePageMutex").apply { isAccessible = true }.get(vm) as Mutex
        @Suppress("UNCHECKED_CAST")
        val stream = ChatViewModel::class.java.getDeclaredField("_streamingMessage").apply { isAccessible = true }.get(vm) as MutableStateFlow<ChatMessage?>
        runBlocking { gate.lock() }
        try {
            searchHere("Ancient needle"); select(ancient)
            searchHere("Second beacon"); select(beacon)
            rule.runOnUiThread {
                stream.value = ChatMessage("streaming", "s", MessageRole.ASSISTANT, "Synthetic stream A", createdAt = 9999, updatedAt = 9999)
            }
            val insets = WindowInsetsCompat.Builder().setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, 220)).build()
            rule.runOnUiThread { ViewCompat.dispatchApplyWindowInsets(rule.activity.window.decorView, insets) }
            rule.runOnUiThread { stream.value = stream.value!!.copy(content = "Synthetic stream B") }
        } finally { gate.unlock() }
        waitText(beacon); rule.onNodeWithText(beacon, substring = true).assertIsDisplayed(); confirmDraft()
        rule.runOnUiThread { stream.value = null }
        rule.onAllNodes(hasScrollAction()).onFirst().performScrollToIndex(20)
        rule.waitForIdle(); hierarchy("after-interleaving-and-scroll")
        note("PASS actual Screen A/B cancellation with page mutex gate, controlled stream and dispatched IME insets, B visible and subsequent scroll allowed; dispatched insets is host simulation, not real keyboard")
    }

    @Test fun targetDeletedAfterWindowLoadBeforeLayoutDoesNotHangOrLoseDraft() {
        val vm = showChat()
        val gate = ChatViewModel::class.java.getDeclaredField("messagePageMutex").apply { isAccessible = true }.get(vm) as Mutex
        runBlocking { gate.lock() }
        var held = true
        searchHere("Ancient needle")
        try {
            select(ancient)
            rule.waitForIdle()
            // Let the real Screen consume selection normally, blocked at the VM page
            // mutex. Pause layout only after that, then release the actual page load.
            rule.mainClock.autoAdvance = false
            gate.unlock(); held = false
            note("stage=selection-consumed-with-page-gate; load released while layout paused")
            awaitVm { vm.messages.value.any { it.id == "m0" } }
            note("stage=target-window-loaded; layout remains paused")
            rule.runOnUiThread { vm.deleteMessage("m0") }
            awaitVm { runBlocking { app.chatRepository.getMessage("m0", "s") == null } }
            note("stage=target-deleted-in-real-repository; releasing layout")
            rule.mainClock.advanceTimeByFrame()
        } finally {
            if (held) gate.unlock()
            rule.mainClock.autoAdvance = true
        }
        try {
            rule.waitForIdle()
            awaitVm { ShadowToast.getTextOfLatestToast()?.toString()?.contains("无法定位") == true }
        } finally {
            note("stage=feedback-observed; latestToast=${ShadowToast.getTextOfLatestToast()}; targetInVm=${vm.messages.value.any { it.id == "m0" }}; pageLoading=${vm.messagePageLoading.value}")
            hierarchy("feedback-final-state")
        }
        confirmDraft(); hierarchy("deleted-target")
        rule.onNodeWithContentDescription("搜索此会话").assertExists()
        note("PASS actual target deletion after window load before resumed layout; failure feedback and draft retained")
    }

    @Test fun corruptReadShowsErrorAndRetryUsesTheSameUserControl() {
        showChat()
        val bad = File(files, "entities/chat_messages/s_broken.json").also { it.writeText("{invalid") }
        rule.onNodeWithContentDescription("搜索此会话").performClick(); query("Ancient needle")
        waitText("未能完整读取会话"); hierarchy("read-error")
        assertTrue(bad.delete()); rule.onNodeWithText("重新查找").performClick(); waitText("找到 1 条")
        select(ancient); waitText(ancient); rule.onNodeWithText(ancient, substring = true).assertIsDisplayed(); confirmDraft()
        note("PASS visible read error -> actual retry button -> old-message selection; no false empty-success")
    }
    @Test fun actualSearchPanelReportsCompleteCountAndDisplayLimit() {
        runBlocking {
            repeat(205) { i -> app.jsonFileStorage.saveEntity("chat_messages", "s_limit$i",
                ChatMessage("limit$i", "s", MessageRole.ASSISTANT, "many-matches $i",
                    sourceTurnId = "limit-turn-$i", sourceTurnOrder = 165L + i, timelineTurn = 165L + i,
                    createdAt = 10000L + i, updatedAt = 10000L + i), ChatMessage.serializer()) }
        }
        showChat()
        rule.onNodeWithContentDescription("搜索此会话").performClick(); query("many-matches")
        waitText("共 205 条，显示前 200 条")
        rule.onNodeWithText("关闭").assertIsDisplayed().performClick(); confirmDraft()
        hierarchy("complete-count-and-limit")
        note("PASS actual panel full count 205 / displayed cap 200, close remains accessible; no API/model needed")
    }

    @Test fun ordinaryLegacySourceTurnMigrationExplainsWhyLegacyFileBytesCanChange() {
        runBlocking {
            val id = "legacy-control"
            app.jsonFileStorage.saveEntity("chat_sessions", id, ChatSession.create("card", "Legacy control").copy(id = id), ChatSession.serializer())
            val legacy = ChatMessage("legacy", id, MessageRole.ASSISTANT, "Legacy plain body", createdAt = 1, updatedAt = 1)
            app.jsonFileStorage.saveEntity("chat_messages", "${id}_legacy", legacy, ChatMessage.serializer())
            val file = File(files, "entities/chat_messages/${id}_legacy.json")
            val beforeText = file.readText(); val before = Json.parseToJsonElement(beforeText).jsonObject
            app.chatRepository.ensureSourceTurns(id)
            val afterText = file.readText(); val after = Json.parseToJsonElement(afterText).jsonObject
            val changed = (before.keys + after.keys).filter { before[it] != after[it] }.toSet()
            assertEquals(setOf("sourceTurnId", "sourceTurnOrder", "timelineTurn"), changed)
            assertEquals(before["content"], after["content"])
            assertEquals(before["id"], after["id"]); assertEquals(before["sessionId"], after["sessionId"])
            File(proofDir, method.methodName + "-before.json").writeText(beforeText)
            File(proofDir, method.methodName + "-after.json").writeText(afterText)
            note("PASS normal production ensureSourceTurns changes only its three migration fields; this is a separate legacy control, not a claim that a previous unexplained hash is retroactively PASS")
        }
    }

}
