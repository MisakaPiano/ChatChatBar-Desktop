package com.example.chatbar.validation

import android.app.Application
import android.os.Looper
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.activity.ComponentActivity
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.example.chatbar.ChatBarApp
import com.example.chatbar.MainNavigation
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
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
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
@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp", application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatSearchFallbackPagingHostUiTest {
    // Queue resumed effects on the Compose test scheduler. The default unconfined
    // dispatcher can resume an effect on an IO worker after a real storage error,
    // which is not the Android Main-looper contract of a production LaunchedEffect.
    private val effectDispatcher = StandardTestDispatcher()
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>(effectContext = effectDispatcher)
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
        note("stage=synthetic-application-setup; sdk=${android.os.Build.VERSION.SDK_INT}; graphics=native; not-emulator")
        val base = ApplicationProvider.getApplicationContext<Application>()
        app = ChatBarApp()
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java).apply { isAccessible = true }.invoke(app, base)
        ChatBarApp::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, app)
        // No onCreate/bootstrap, no community readiness: only the real dependency constructors.
        rule.runOnUiThread {
            ChatBarApp::class.java.getDeclaredMethod("initializeDependencies").apply { isAccessible = true }.invoke(app)
        }
        app.presetCatalogService.javaClass.getDeclaredField("initialized").apply{isAccessible=true}.setBoolean(app.presetCatalogService,true)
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
        org.robolectric.shadows.ShadowLog.getLogsForTag("PR26ReadProbe").forEach { note("PROBE " + it.msg) }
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
            // Drive queued continuations without advancing a deliberately paused
            // frame clock. IO completion must not depend on releasing layout first.
            effectDispatcher.scheduler.runCurrent()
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
        rule.onNode(hasText(value) and hasAnyAncestor(isDialog()) and hasClickAction() and !hasSetTextAction()).performClick()
    }
    private fun searchHere(value: String) {
        rule.onNodeWithContentDescription("搜索此会话").performClick(); query(value); waitText("找到 1 条")
    }
    private fun confirmDraft() = runBlocking {
        assertEquals(draft, app.chatRepository.getSessionDraft("s"))
        assertEquals("other unsent draft", app.chatRepository.getSessionDraft("other"))
    }

    // Observe the actual list state captured by its production accessibility action.
    // No replacement list, locator callback or product-source hook is installed.
    private fun foundationObject(roots: List<Any>, matches: (Any) -> Boolean): Any {
        val queue = java.util.ArrayDeque<Pair<Any, Int>>()
        roots.forEach { queue.add(it to 0) }
        val seen = java.util.IdentityHashMap<Any, Boolean>()
        while (queue.isNotEmpty() && seen.size < 250) {
            val (value, depth) = queue.removeFirst()
            if (seen.put(value, true) != null) continue
            if (matches(value)) return value
            if (depth >= 7) continue
            var type: Class<*>? = value.javaClass
            while (type != null && type.name.startsWith("androidx.compose.")) {
                for (field in type.declaredFields) {
                    if (java.lang.reflect.Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                    val child = runCatching { field.isAccessible = true; field.get(value) }.getOrNull() ?: continue
                    if (child.javaClass.name.startsWith("androidx.compose.foundation.")) queue.add(child to depth + 1)
                }
                type = type.superclass
            }
        }
        error("actual foundation observation target not found; visited=${seen.keys.map { it.javaClass.name }}")
    }
    private fun actualListState(): LazyListState {
        val node = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).onFirst().fetchSemanticsNode()
        val action = requireNotNull(node.config[SemanticsActions.ScrollToIndex].action)
        return foundationObject(listOf(action)) { it is LazyListState } as LazyListState
    }
    private fun field(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name).also { it.isAccessible = true }.get(owner)
    private fun activeMutationJob(mutator: Any): Job? {
        val reference = requireNotNull(field(mutator, "currentMutator"))
        val mutation = if (reference is java.util.concurrent.atomic.AtomicReference<*>) reference.get()
            else reference.javaClass.getMethod("get").invoke(reference)
        return mutation?.let { field(it, "job") as Job }
    }
    private fun messageBytes() = File(files, "entities/chat_messages").listFiles()!!.filter { it.extension == "json" }
        .associate { it.name to digest(it) }

    private var observedImeBottom = 0
    private var observedComposeView: android.view.View? = null
    private var observedFrameClock: MonotonicFrameClock? = null
    private fun showChatWithImeObservation(): ChatViewModel {
        val vm = newChat()
        rule.setContent {
            ChatBarTheme {
                val scope = rememberCoroutineScope()
                val bottom = WindowInsets.ime.getBottom(LocalDensity.current)
                val view = LocalView.current
                SideEffect {
                    observedImeBottom = bottom
                    observedComposeView = view
                    observedFrameClock = scope.coroutineContext[MonotonicFrameClock]
                }
                ChatScreen("s", onBack = {}, viewModel = vm)
            }
        }
        awaitVm { vm.initialMessageLoadCompleted.value && vm.messages.value.isNotEmpty() }
        rule.waitForIdle()
        return vm
    }
    private fun dispatchIme(bottom: Int) {
        val insets = WindowInsetsCompat.Builder().setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, bottom))
            .setVisible(WindowInsetsCompat.Type.ime(), bottom > 0).build()
        rule.runOnUiThread { ViewCompat.dispatchApplyWindowInsets(requireNotNull(observedComposeView), insets) }
    }
    private fun continuationTrace(start: Any): List<StackTraceElement> {
        val result = mutableListOf<StackTraceElement>()
        val seen = java.util.IdentityHashMap<Any, Boolean>()
        val queue = java.util.ArrayDeque<Pair<Any, Int>>()
        queue.add(start to 0)
        while (queue.isNotEmpty() && seen.size < 60) {
            val (value, depth) = queue.removeFirst()
            if (seen.put(value, true) != null || depth > 14) continue
            runCatching { value.javaClass.getMethod("getStackTraceElement").apply { isAccessible = true }.invoke(value) as? StackTraceElement }
                .getOrNull()?.let(result::add)
            runCatching { value.javaClass.getMethod("getCallerFrame").apply { isAccessible = true }.invoke(value) }
                .getOrNull()?.let { queue.add(it to depth + 1) }
            // Compose's applying interceptor can wrap a Continuation without exposing
            // CoroutineStackFrame. Follow only actual continuation delegates/completions.
            val metadata = value.javaClass.declaredAnnotations.firstOrNull {
                it.annotationClass.java.name == "kotlin.coroutines.jvm.internal.DebugMetadata"
            }
            if (metadata != null) runCatching {
                val type = metadata.annotationClass.java
                val lines = type.getMethod("l").invoke(metadata) as IntArray
                val label = (field(value, "label") as Int and Int.MAX_VALUE) - 1
                if (label in lines.indices) result += StackTraceElement(
                    type.getMethod("c").invoke(metadata) as String,
                    type.getMethod("m").invoke(metadata) as String,
                    type.getMethod("f").invoke(metadata) as String,
                    lines[label]
                )
            }
            var type: Class<*>? = value.javaClass
            while (type != null && type != Any::class.java) {
                for (slot in type.declaredFields) {
                    if (java.lang.reflect.Modifier.isStatic(slot.modifiers) || slot.type.isPrimitive) continue
                    val child = runCatching { slot.isAccessible = true; slot.get(value) }.getOrNull() ?: continue
                    if (child is kotlin.coroutines.Continuation<*>) queue.add(child to depth + 1)
                }
                type = type.superclass
            }
        }
        return result.distinct()
    }
    private fun broadcastClock(): Any {
        var clock: Any = requireNotNull(observedFrameClock) { "composition frame clock was not observed" }
        repeat(4) {
            if (clock.javaClass.name == "androidx.compose.runtime.BroadcastFrameClock") return clock
            val nested = clock.javaClass.declaredFields.firstOrNull { MonotonicFrameClock::class.java.isAssignableFrom(it.type) }
                ?: error("unexpected observed frame clock ${clock.javaClass.name}; fields=${clock.javaClass.declaredFields.map { it.name }}")
            nested.isAccessible = true
            clock = requireNotNull(nested.get(clock))
        }
        error("composition frame-clock wrapper depth exceeded")
    }
    private data class ImeFrameGate(val awaiter: Any, val continuation: CancellableContinuation<*>, val trace: List<StackTraceElement>)
    private val capturedImeFrames = java.util.ArrayDeque<ImeFrameGate>()
    private var captureNextImeFrame = false
    private var clockNotificationField: java.lang.reflect.Field? = null
    private var clockNotificationOwner: Any? = null
    private var originalClockNotification: (() -> Unit)? = null
    private var observingClockNotification = false
    private fun capturePendingImeFrame() {
        if (!captureNextImeFrame) return
        imeFrameWait(removeUntilReleased = true)?.let {
            capturedImeFrames.add(it)
            captureNextImeFrame = false
            note("stage=original-IME-waiter-captured-on-registration; trace=${it.trace}")
        }
    }
    private fun observeImeFrameRegistration() = rule.runOnUiThread {
        val clock = broadcastClock()
        val notification = clock.javaClass.getDeclaredField("onNewAwaiters").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val original = notification.get(clock) as? (() -> Unit)
        originalClockNotification = original
        clockNotificationOwner = clock
        clockNotificationField = notification
        val observer: () -> Unit = {
            if (!observingClockNotification) {
                observingClockNotification = true
                try { capturePendingImeFrame() } finally { observingClockNotification = false }
            }
            // Preserve the real recomposer notification; observe before a Main idle
            // can deliver the frame and make this transient wait impossible to poll.
            original?.invoke()
        }
        notification.set(clock, observer)
    }
    private fun restoreImeFrameRegistration() = rule.runOnUiThread {
        captureNextImeFrame = false
        clockNotificationField?.set(clockNotificationOwner, originalClockNotification)
        clockNotificationField = null
        while (capturedImeFrames.isNotEmpty()) releaseImeFrame(capturedImeFrames.removeFirst())
    }
    private fun imeFrameWait(removeUntilReleased: Boolean = false): ImeFrameGate? = rule.runOnUiThread {
        val clock = broadcastClock()
        // This pinned runtime owns pending frames through AwaiterQueue, not a clock list.
        val queue = requireNotNull(field(clock, "queue"))
        val lock = requireNotNull(field(queue, "lock"))
        synchronized(lock) {
            val pending = requireNotNull(field(queue, "awaiters")) as androidx.collection.ObjectList<*>
            val awaiters = (0 until pending.size).mapNotNull { pending[it] }
            for (awaiter in awaiters) {
                val continuation = field(awaiter, "continuation") as? CancellableContinuation<*> ?: continue
                val trace = continuationTrace(continuation)
                if (removeUntilReleased) note("frame-registration-probe; continuation=${continuation.javaClass.name}; trace=$trace")
                // Fixed e11 production line1112 is the IME effect's withFrameNanos.
                if (trace.any { it.fileName == "ChatScreen.kt" && it.lineNumber == System.getProperty("reviewImeLine", "1112").toInt() }) {
                    if (removeUntilReleased) {
                        // Use the queue's real dispatch operation so its version/count and
                        // cancellation bookkeeping remain valid. Hold only this original
                        // awaiter; forward all others through their original resume method.
                        val dispatch: (Any) -> Unit = { other ->
                            if (other !== awaiter) resumeFrameAwaiter(other)
                        }
                        queue.javaClass.getDeclaredMethod("flushAndDispatchAwaiters", kotlin.jvm.functions.Function1::class.java)
                            .apply { isAccessible = true }.invoke(queue, dispatch)
                    }
                    return@synchronized ImeFrameGate(awaiter, continuation, trace)
                }
            }
            null
        }
    }
    private fun awaitImeFrame(): ImeFrameGate {
        repeat(10) {
            val captured = rule.runOnUiThread {
                capturePendingImeFrame()
                if (observedImeBottom > 0) capturedImeFrames.pollFirst() else null
            }
            if (captured != null) return captured
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            rule.mainClock.advanceTimeByFrame()
        }
        error("IME Screen frame wait not observed; bottom=$observedImeBottom; clock=${observedFrameClock?.javaClass?.name}")
    }
    private fun releaseImeFrame(gate: ImeFrameGate) {
        rule.runOnUiThread { resumeFrameAwaiter(gate.awaiter) }
    }
    private fun resumeFrameAwaiter(awaiter: Any) {
        awaiter.javaClass.getDeclaredMethod("resume", java.lang.Long.TYPE).apply { isAccessible = true }
            .invoke(awaiter, rule.mainClock.currentTime * 1_000_000L)
    }

    @Test @Config(sdk = [34])
    fun imeFrameAlreadyWaitingCannotStealSearchAndNormalFollowingStillWorks() {
        // Start the ordinary entry at the synthetic saved latest anchor. The existing
        // bottom button scrolls its loaded window; it does not promise to load all history.
        runBlocking { app.chatRepository.updateScrollPosition(ChatScrollPosition("s", "m329", scrollOffset = 0, capturedAt = 2)) }
        val vm = showChatWithImeObservation()
        val state = actualListState()
        val bytes = messageBytes()
        var held: ImeFrameGate? = null
        try {
            waitText("Ordinary line 329")
            rule.waitForIdle()
            assertTrue(state.layoutInfo.visibleItemsInfo.any { it.key == "m329" })
            assertFalse(state.canScrollForward)
            assertEquals(0, observedImeBottom)
            observeImeFrameRegistration()
            captureNextImeFrame = true
            rule.mainClock.autoAdvance = false
            dispatchIme(240)
            val normal = awaitImeFrame()
            assertTrue(observedImeBottom > 0)
            assertTrue(normal.continuation.isActive)
            note("stage=normal-IME-frame-wait; bottom=$observedImeBottom; trace=${normal.trace}")
            releaseImeFrame(normal)
            rule.mainClock.advanceTimeByFrame()
            rule.mainClock.autoAdvance = true
            rule.waitForIdle()
            assertTrue(normal.continuation.isCompleted)
            assertFalse(state.canScrollForward)
            assertTrue(state.layoutInfo.visibleItemsInfo.any { it.key == "m329" })
            note("stage=normal-IME-follow-completed; bottom-key=m329; canScrollForward=false")
            dispatchIme(0); rule.waitForIdle(); assertEquals(0, observedImeBottom)
            searchHere("Ancient needle")
            captureNextImeFrame = true
            rule.mainClock.autoAdvance = false
            dispatchIme(280)
            held = awaitImeFrame()
            assertTrue(observedImeBottom > 0)
            note("stage=actual-IME-frame-held-before-search; bottom=$observedImeBottom; trace=${held!!.trace}")
            select(ancient)
            rule.mainClock.autoAdvance = true
            waitText(ancient)
            rule.onNodeWithText(ancient, substring = true).assertIsDisplayed()
            assertTrue(vm.messages.value.any { it.id == "m0" })
            assertTrue(state.layoutInfo.visibleItemsInfo.any { it.key == "m0" })
            assertTrue("old actual IME frame continuation must be cancelled by search", held!!.continuation.isCancelled)
            note("stage=search-target-visible-before-old-IME-frame-release; target=m0; heldContinuationCancelled=true")
            releaseImeFrame(held!!); held = null
            rule.mainClock.advanceTimeByFrame(); rule.waitForIdle()
            assertTrue(state.layoutInfo.visibleItemsInfo.any { it.key == "m0" })
            dispatchIme(0); rule.waitForIdle()
            assertTrue(state.layoutInfo.visibleItemsInfo.any { it.key == "m0" })
            confirmDraft(); assertEquals(bytes, messageBytes())
            note("PASS actual positive Screen IME at line1112 held before selection, search cancels old continuation, late frame cannot steal m0; normal following control and all message bytes/drafts preserved")
        } finally {
            rule.mainClock.autoAdvance = true
            held?.let { runCatching { releaseImeFrame(it) } }
            runCatching { restoreImeFrameRegistration() }
            runCatching { dispatchIme(0) }
            note("IME-final bottom=$observedImeBottom; key=${state.layoutInfo.visibleItemsInfo.firstOrNull()?.key}; pageLoading=${vm.messagePageLoading.value}")
            hierarchy("ime-final")
        }
    }

    @Test fun inFlightStreamCancellationRestoresExactViewportCaptureAndAutomaticPaging() {
        val vm = showChat()
        val state = actualListState()
        val bytes = messageBytes()
        val first = state.layoutInfo.visibleItemsInfo.first()
        assertEquals("m150", first.key)
        assertEquals(13, state.firstVisibleItemScrollOffset)
        note("stage=actual-ordinary-viewport; key=${first.key}; offset=${state.firstVisibleItemScrollOffset}")
        searchHere("Ancient needle")
        val mutator = foundationObject(listOf(state)) { it.javaClass.name == "androidx.compose.foundation.MutatorMutex" }
        val gate = requireNotNull(field(mutator, "mutex")) as Mutex
        @Suppress("UNCHECKED_CAST")
        val stream = ChatViewModel::class.java.getDeclaredField("_streamingMessage").apply { isAccessible = true }.get(vm) as MutableStateFlow<ChatMessage?>
        runBlocking { gate.lock() }
        var held = true
        try {
            assertFalse(state.isScrollInProgress)
            rule.runOnUiThread { stream.value = ChatMessage("stream-gated", "s", MessageRole.ASSISTANT, "Synthetic in-flight stream", createdAt = 9999, updatedAt = 9999) }
            rule.waitForIdle()
            awaitVm { activeMutationJob(mutator)?.isActive == true }
            val oldScroll = requireNotNull(activeMutationJob(mutator))
            assertTrue(oldScroll.isActive)
            note("stage=actual-stream-scroll-suspended-at-real-mutator-mutex; oldJobActive=true")
            select(ancient)
            awaitVm { vm.messages.value.any { it.id == "m0" } && oldScroll.isCancelled }
            note("stage=search-loaded-old-target-and-cancelled-in-flight-stream; oldJobCancelled=${oldScroll.isCancelled}")
            gate.unlock(); held = false
            waitText(ancient)
            rule.onNodeWithText(ancient, substring = true).assertIsDisplayed()
            assertTrue(state.layoutInfo.visibleItemsInfo.any { it.key == "m0" })
            rule.runOnUiThread { stream.value = null }
            rule.waitForIdle()
            assertTrue(state.layoutInfo.visibleItemsInfo.any { it.key == "m0" })

            val captureBefore = runBlocking { app.chatRepository.getScrollPosition("s")?.capturedAt ?: 0L }
            rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).onFirst().performScrollToIndex(20)
            rule.waitForIdle()
            val expectedKey = state.layoutInfo.visibleItemsInfo.first().key as String
            val expectedOffset = state.firstVisibleItemScrollOffset
            awaitVm {
                runBlocking { app.chatRepository.getScrollPosition("s") }?.let {
                    it.anchorMessageId == expectedKey && it.scrollOffset == expectedOffset && it.capturedAt > captureBefore
                } == true
            }
            note("stage=actual-capture-resumed; key=$expectedKey; offset=$expectedOffset; persistedAfterSearch=true")
            assertTrue(vm.hasNewerMessages.value)
            val lastBefore = vm.messages.value.last().id
            rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).onFirst().performScrollToIndex(vm.messages.value.lastIndex)
            // Drive the existing production 200ms paging debounce; no added real-time sleep.
            rule.mainClock.advanceTimeBy(250)
            rule.waitForIdle()
            awaitVm { vm.messages.value.last().id != lastBefore && !vm.messagePageLoading.value }
            note("stage=automatic-paging-resumed; oldLast=$lastBefore; newLast=${vm.messages.value.last().id}")
            rule.onNodeWithContentDescription("发送").assertIsNotEnabled().performTouchInput { click() }
            rule.waitForIdle(); confirmDraft()
            assertEquals(bytes, messageBytes())
            note("PASS real Screen cancelled an already suspended streaming scroll, correct target key, exact initial offset, resumed capture+automatic paging, disabled Send and all persisted message bytes/drafts retained")
        } finally {
            if (held) gate.unlock()
            rule.runOnUiThread { stream.value = null }
            note("finalList key=${state.layoutInfo.visibleItemsInfo.firstOrNull()?.key}; offset=${state.firstVisibleItemScrollOffset}; scrolling=${state.isScrollInProgress}; pageLoading=${vm.messagePageLoading.value}")
            hierarchy("in-flight-final")
        }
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
            awaitVm { !File(files, "entities/chat_messages/s_m0.json").exists() }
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
        val state = actualListState()
        note("after-in-chat-deletion key=${state.layoutInfo.visibleItemsInfo.firstOrNull()?.key}; offset=${state.firstVisibleItemScrollOffset}")
        assertEquals("m150", state.layoutInfo.visibleItemsInfo.first().key)
        assertEquals(13, state.firstVisibleItemScrollOffset)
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


    @Test fun staleHomeResultRestoresSavedViewportAndDisposalDoesNotReplaceIt() {
        val homeVm = rule.runOnUiThread { HomeViewModel().also { home = it } }
        var chat: ChatViewModel? = null
        var leave: (() -> Unit)? = null
        val before = messageBytes()
        rule.setContent {
            var route by remember { mutableStateOf<ChatRoute?>(null) }
            ChatBarTheme {
                val current = route
                if (current == null) HomeScreen(onNavigate = {
                    // Actual result was found, but its message disappears before Chat is composed.
                    runBlocking { app.chatRepository.deleteMessage("m0", "s") }
                    route = it as? ChatRoute
                }, viewModel = homeVm)
                else {
                    val vm = remember(current.sessionId) { ChatViewModel(current.sessionId).also { vms.add(it); chat = it } }
                    leave = { route = null }
                    ChatScreen(current.sessionId, onBack = { route = null }, viewModel = vm, initialMessageId = current.messageId)
                }
            }
        }
        rule.onNodeWithContentDescription("搜索会话与消息").performClick()
        query("Ancient needle"); waitText("找到 1 条"); select(ancient)
        awaitVm { chat?.initialMessageLoadCompleted?.value == true && ShadowToast.getTextOfLatestToast()?.toString()?.contains("无法定位") == true }
        rule.waitForIdle()
        val state = actualListState()
        note("observed-after-stale-route key=${state.layoutInfo.visibleItemsInfo.firstOrNull()?.key}; offset=${state.firstVisibleItemScrollOffset}; saved=${runBlocking { app.chatRepository.getScrollPosition("s") }}")
        hierarchy("stale-home-after-feedback")
        assertEquals("m150", state.layoutInfo.visibleItemsInfo.first().key)
        assertEquals(13, state.firstVisibleItemScrollOffset)
        confirmDraft()
        rule.runOnUiThread { requireNotNull(leave).invoke() }; rule.waitForIdle()
        awaitVm { runBlocking { app.chatRepository.getScrollPosition("s") }?.let { it.anchorMessageId == "m150" && it.scrollOffset == 13 } == true }
        assertEquals(before - "s_m0.json", messageBytes())
        note("PASS actual Home selection with intervening deletion restores m150/13; dispose retains it; other messages and both drafts preserved")
    }

    @Test fun leavingPendingHomeJumpKeepsDurableViewport() {
        val vm = newChat()
        val pageGate = ChatViewModel::class.java.getDeclaredField("messagePageMutex").apply { isAccessible = true }.get(vm) as Mutex
        runBlocking { pageGate.lock() }
        var visible by mutableStateOf(true)
        val before = messageBytes()
        try {
            rule.setContent { ChatBarTheme { if (visible) ChatScreen("s", onBack = {}, viewModel = vm, initialMessageId = "m0") } }
            awaitVm { vm.initialMessageLoadCompleted.value && vm.messages.value.isNotEmpty() }
            rule.waitForIdle()
            note("stage=initial-load-complete; search-page-lock-held; leaving-before-target-confirmed")
            rule.runOnUiThread { visible = false }; rule.waitForIdle()
        } finally { pageGate.unlock() }
        awaitVm { !vm.messagePageLoading.value }; rule.waitForIdle()
        val position = runBlocking { app.chatRepository.getScrollPosition("s") }!!
        note("observed-after-pending-disposal saved=$position")
        assertEquals("m150", position.anchorMessageId); assertEquals(13, position.scrollOffset)
        confirmDraft(); assertEquals(before, messageBytes())
        note("PASS disposal before original search completes preserves durable anchor, offset, messages and drafts")
    }


    @Test fun layoutTimeoutRestoresPreSearchViewportAndPreservesFiles() {
        showChat()
        val state = actualListState()
        assertEquals("m150", state.layoutInfo.visibleItemsInfo.first().key)
        assertEquals(13, state.firstVisibleItemScrollOffset)
        val bytes = messageBytes()
        searchHere("Ancient needle")
        val mutator = foundationObject(listOf(state)) { it.javaClass.name == "androidx.compose.foundation.MutatorMutex" }
        val gate = requireNotNull(field(mutator, "mutex")) as Mutex
        runBlocking { gate.lock() }
        try {
            select(ancient)
            awaitVm { activeMutationJob(mutator)?.isActive == true }
            val timedScroll = requireNotNull(activeMutationJob(mutator))
            note("stage=actual-search-scroll-waiting; advancing-existing-Main-timeout")
            rule.runOnUiThread { Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(5100)) }
            // The production dispatcher may use a real delay source. Do not release
            // the real scroll mutex before the original timed operation is cancelled.
            awaitVm { timedScroll.isCancelled }
            note("stage=original-search-scroll-cancelled-by-existing-timeout")
        } finally { gate.unlock() }
        rule.waitForIdle()
        awaitVm { ShadowToast.getTextOfLatestToast()?.toString()?.contains("布局尚未就绪") == true }
        note("observed-after-timeout key=${state.layoutInfo.visibleItemsInfo.firstOrNull()?.key}; offset=${state.firstVisibleItemScrollOffset}; toast=${ShadowToast.getTextOfLatestToast()}")
        hierarchy("layout-timeout")
        assertEquals("m150", state.layoutInfo.visibleItemsInfo.first().key)
        assertEquals(13, state.firstVisibleItemScrollOffset)
        confirmDraft(); assertEquals(bytes, messageBytes())
        note("PASS actual production locator timeout restored prior window/offset; message files and both drafts unchanged")
    }


    private class ReviewRoute(val chat: () -> ChatViewModel?, val leave: () -> Unit)
    private fun homeFailureRoute(
        beforeChatCompose: (ChatViewModel) -> Unit = {},
        beforeNavigation: (ChatRoute) -> Unit
    ): ReviewRoute {
        val homeVm = rule.runOnUiThread { HomeViewModel().also { home = it } }
        var currentChat: ChatViewModel? = null
        var goBack: (() -> Unit)? = null
        rule.setContent {
            var route by remember { mutableStateOf<ChatRoute?>(null) }
            ChatBarTheme {
                val current = route
                if (current == null) HomeScreen(onNavigate = {
                    val next = it as ChatRoute
                    beforeNavigation(next)
                    route = next
                }, viewModel = homeVm)
                else {
                    val vm = remember(current.sessionId) { ChatViewModel(current.sessionId).also { vms.add(it); currentChat = it; beforeChatCompose(it) } }
                    goBack = { route = null }
                    ChatScreen(current.sessionId, onBack = { route = null }, viewModel = vm, initialMessageId = current.messageId)
                }
            }
        }
        return ReviewRoute({ currentChat }, { rule.runOnUiThread { requireNotNull(goBack).invoke() } })
    }
    private fun <T> readWithoutBlockingMain(block: suspend () -> T): T {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val result = scope.async { block() }
        return try { awaitVm { result.isCompleted }; runBlocking { result.await() } } finally { scope.cancel() }
    }
    @Test fun missingHomeTargetWithoutSavedPositionReturnsToOrdinaryLatestWindow() {
        runBlocking { app.chatRepository.deleteScrollPosition("s") }
        val before = messageBytes()
        val route = homeFailureRoute { runBlocking { app.chatRepository.deleteMessage("m0", "s") } }
        rule.onNodeWithContentDescription("搜索会话与消息").performClick()
        query("Ancient needle"); waitText("找到 1 条"); select(ancient)
        awaitVm { route.chat()?.initialMessageLoadCompleted?.value == true && ShadowToast.getTextOfLatestToast()?.toString()?.contains("无法定位") == true }
        rule.waitForIdle()
        rule.onNodeWithText("Ordinary line 329", substring = true).assertIsDisplayed()
        assertEquals("m329", route.chat()!!.messages.value.last().id)
        val state = actualListState()
        assertTrue(state.layoutInfo.visibleItemsInfo.any { it.key == "m329" })
        confirmDraft(); assertEquals(before - "s_m0.json", messageBytes())
        note("PASS no stored position: failed Home target returns to actual latest m329, not the failed target window; all other message bytes/drafts retained")
    }
    @Test fun unreadableOriginalAnchorRemainsUncommittedAndCanBeRetried() {
        val anchor = File(files, "entities/chat_messages/s_m150.json")
        val original = anchor.readBytes(); val before = messageBytes()
        val route = homeFailureRoute {
            runBlocking { app.chatRepository.deleteMessage("m0", "s") }
            anchor.writeText("{invalid synthetic saved anchor")
        }
        rule.onNodeWithContentDescription("搜索会话与消息").performClick()
        query("Ancient needle"); waitText("找到 1 条"); select(ancient)
        awaitVm { route.chat()?.initialMessageLoadCompleted?.value == true && ShadowToast.getTextOfLatestToast()?.toString()?.contains("无法定位") == true }
        rule.waitForIdle()
        val toast = ShadowToast.getTextOfLatestToast()?.toString().orEmpty()
        // Failure diagnostics force disposal only on the already-wrong branch. The
        // passing branch stays in the actual ChatScreen and exercises its retry UI.
        if (!toast.contains("原阅读位置已保留")) {
            route.leave(); rule.waitForIdle()
            val overwritten = readWithoutBlockingMain {
                withTimeout(10_000) {
                    var current = app.chatRepository.getScrollPosition("s")!!
                    while (current.capturedAt <= 1L) { delay(10); current = app.chatRepository.getScrollPosition("s")!! }
                    current
                }
            }
            note("FAIL diagnostic unreadable anchor: toast=$toast; after-disposal=$overwritten")
        }
        assertTrue("An unreadable saved anchor must not be accepted as a successful fallback", toast.contains("原阅读位置已保留"))
        val retained = readWithoutBlockingMain { app.chatRepository.getScrollPosition("s") }!!
        assertEquals("m150", retained.anchorMessageId); assertEquals(13, retained.scrollOffset); assertEquals(1L, retained.capturedAt)
        confirmDraft()
        note("stage=unreadable-anchor-retained; durable=m150/13/version1; draft-retained=true; retry-next")
        anchor.writeBytes(original)
        rule.onNodeWithContentDescription("搜索此会话").assertIsEnabled()
        searchHere("Ordinary line 150"); select("Ordinary line 150"); waitText("Ordinary line 150")
        rule.onNodeWithText("Ordinary line 150", substring = true).assertIsDisplayed()
        confirmDraft(); assertEquals(before - "s_m0.json", messageBytes())
        note("PASS unreadable original anchor retains durable m150/13/version1; after synthetic file recovery, same Screen search retry works and all other bytes/drafts remain")
    }

    /** Actual ChatScreen saveable entry state; not physical process death or Nav3 acceptance. */
    @Test fun consumedInitialTargetDoesNotReplaceTheLaterBookmarkAfterStateRestore() {
        val original=messageBytes()
        val vm=newChat()
        val restoration=StateRestorationTester(rule)
        restoration.setContent {ChatBarTheme {ChatScreen("s",onBack={},initialMessageId="m0",viewModel=vm)}}
        awaitVm{vm.initialMessageLoadCompleted.value && vm.messages.value.any{it.id=="m0"}}
        waitText(ancient);rule.onNodeWithText(ancient,substring=true).assertIsDisplayed()
        rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).onFirst().performScrollToIndex(20)
        rule.waitForIdle()
        val list=actualListState()
        val expectedKey=rule.runOnIdle{list.layoutInfo.visibleItemsInfo.first().key as String}
        val expectedOffset=rule.runOnIdle{list.firstVisibleItemScrollOffset}
        assertNotEquals("m0",expectedKey)
        awaitVm{runBlocking{app.chatRepository.getScrollPosition("s")}?.let{it.anchorMessageId==expectedKey && it.scrollOffset==expectedOffset}==true}
        hierarchy("before-entry-state-restore")
        note("before-restore key=$expectedKey offset=$expectedOffset")
        restoration.emulateSavedInstanceStateRestore()
        // Drive real queued production effects and page loading, without increasing wall sleeps.
        effectDispatcher.scheduler.runCurrent()
        awaitVm{vm.initialMessageLoadCompleted.value && !vm.messagePageLoading.value}
        rule.waitForIdle();rule.mainClock.advanceTimeBy(500);effectDispatcher.scheduler.runCurrent()
        awaitVm{!vm.messagePageLoading.value};rule.waitForIdle()
        val restored=actualListState()
        hierarchy("after-entry-state-restore")
        note("after-restore key=${restored.layoutInfo.visibleItemsInfo.firstOrNull()?.key} offset=${restored.firstVisibleItemScrollOffset}")
        assertEquals("A consumed initial route cannot replace the later reader bookmark",expectedKey,restored.layoutInfo.visibleItemsInfo.first().key)
        assertEquals(expectedOffset,restored.firstVisibleItemScrollOffset)
        assertEquals(original,messageBytes());confirmDraft()
    }

    @Test fun pendingInitialTargetSurvivesRestoreUntilItActuallyLocates() {
        val original=messageBytes();val vm=newChat()
        val pageGate=ChatViewModel::class.java.getDeclaredField("messagePageMutex").apply{isAccessible=true}.get(vm) as Mutex
        val restoration=StateRestorationTester(rule)
        runBlocking{pageGate.lock()}
        try {
            restoration.setContent{ChatBarTheme{ChatScreen("s",onBack={},initialMessageId="m0",viewModel=vm)}}
            awaitVm{vm.initialMessageLoadCompleted.value && vm.messages.value.isNotEmpty()};rule.waitForIdle()
            restoration.emulateSavedInstanceStateRestore();effectDispatcher.scheduler.runCurrent();rule.waitForIdle()
            val saved=runBlocking{app.chatRepository.getScrollPosition("s")}!!
            assertEquals("m150",saved.anchorMessageId);assertEquals(13,saved.scrollOffset)
            note("pending restored while target loading gated; durable bookmark retained")
        }finally{pageGate.unlock()}
        awaitVm{!vm.messagePageLoading.value && vm.messages.value.any{it.id=="m0"}}
        waitText(ancient);rule.onNodeWithText(ancient,substring=true).assertIsDisplayed()
        hierarchy("pending-target-resumed");assertEquals(original,messageBytes());confirmDraft()
    }
    @Test fun explicitSameResultStillLocatesAgainAfterTheConsumedEntryWasRestored() {
        consumedInitialTargetDoesNotReplaceTheLaterBookmarkAfterStateRestore()
        val original=messageBytes()
        searchHere("Ancient needle");select(ancient);waitText(ancient)
        rule.onNodeWithText(ancient,substring=true).assertIsDisplayed()
        rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).onFirst().performScrollToIndex(15)
        searchHere("Ancient needle");select(ancient);waitText(ancient)
        rule.onNodeWithText(ancient,substring=true).assertIsDisplayed()
        hierarchy("explicit-repeat-after-restore");assertEquals(original,messageBytes());confirmDraft()
    }
    @Test fun ordinaryEntryWithoutInitialSearchRetainsItsReaderBookmark() {
        val original=messageBytes();val vm=newChat();val restoration=StateRestorationTester(rule)
        restoration.setContent{ChatBarTheme{ChatScreen("s",onBack={},viewModel=vm)}}
        awaitVm{vm.initialMessageLoadCompleted.value && vm.messages.value.isNotEmpty()};rule.waitForIdle()
        rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).onFirst().performScrollToIndex(20)
        rule.waitForIdle();val list=actualListState()
        val key=rule.runOnIdle{list.layoutInfo.visibleItemsInfo.first().key as String}
        val offset=rule.runOnIdle{list.firstVisibleItemScrollOffset}
        awaitVm{runBlocking{app.chatRepository.getScrollPosition("s")}?.let{it.anchorMessageId==key && it.scrollOffset==offset}==true}
        restoration.emulateSavedInstanceStateRestore();effectDispatcher.scheduler.runCurrent()
        awaitVm{!vm.messagePageLoading.value};rule.waitForIdle();rule.mainClock.advanceTimeBy(500);effectDispatcher.scheduler.runCurrent();rule.waitForIdle()
        assertEquals(key,actualListState().layoutInfo.visibleItemsInfo.first().key)
        assertEquals(offset,actualListState().firstVisibleItemScrollOffset)
        hierarchy("ordinary-entry-restored");assertEquals(original,messageBytes());confirmDraft()
    }

    @Test fun actualHomeNav3RestoreRetainsBookmarkAndFreshEntriesStillLocate() {
        val original=messageBytes();val restoration=StateRestorationTester(rule)
        restoration.setContent{ChatBarTheme{MainNavigation(tutorialCompleted=true)}}
        rule.waitUntil(15_000){rule.onAllNodesWithContentDescription("搜索会话与消息").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithContentDescription("搜索会话与消息").performClick()
        query("Ancient needle");waitText("找到 1 条");select(ancient);waitText(ancient)
        rule.onNodeWithText(ancient,substring=true).assertIsDisplayed()
        rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).onFirst().performScrollToIndex(20)
        rule.waitForIdle();val list=actualListState()
        val key=rule.runOnIdle{list.layoutInfo.visibleItemsInfo.first().key as String}
        val offset=rule.runOnIdle{list.firstVisibleItemScrollOffset}
        assertNotEquals("m0",key)
        awaitVm{runBlocking{app.chatRepository.getScrollPosition("s")}?.let{it.anchorMessageId==key && it.scrollOffset==offset}==true}
        hierarchy("actual-nav-before-restore");note("actual Nav3 before restore key=$key offset=$offset")
        restoration.emulateSavedInstanceStateRestore();effectDispatcher.scheduler.runCurrent()
        rule.waitUntil(15_000){rule.onAllNodesWithContentDescription("搜索此会话").fetchSemanticsNodes().isNotEmpty() && rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).fetchSemanticsNodes().isNotEmpty()}
        rule.waitForIdle();rule.mainClock.advanceTimeBy(500);effectDispatcher.scheduler.runCurrent();rule.waitForIdle()
        hierarchy("actual-nav-after-restore")
        assertEquals("Actual restored Home search route must retain later bookmark",key,actualListState().layoutInfo.visibleItemsInfo.first().key)
        assertEquals(offset,actualListState().firstVisibleItemScrollOffset)
        rule.onNodeWithContentDescription("返回").performClick()
        rule.waitUntil(15_000){rule.onAllNodesWithContentDescription("搜索会话与消息").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithContentDescription("搜索会话与消息").performClick();query("Second beacon");waitText("找到 1 条");select(beacon);waitText(beacon)
        rule.onNodeWithText(beacon,substring=true).assertIsDisplayed()
        rule.onNodeWithContentDescription("返回").performClick()
        rule.waitUntil(15_000){rule.onAllNodesWithContentDescription("搜索会话与消息").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithContentDescription("搜索会话与消息").performClick();query("OtherOnly");waitText("找到 1 条");select("OtherOnly secret");waitText("OtherOnly secret")
        rule.onNodeWithText("OtherOnly secret",substring=true).assertIsDisplayed()
        hierarchy("actual-new-session-entry");assertEquals(original,messageBytes());confirmDraft()
    }

    @Test fun actualHomeNav3RestoreKeepsANonzeroReaderOffset() {
        val original=messageBytes();val restoration=StateRestorationTester(rule)
        restoration.setContent{ChatBarTheme{MainNavigation(tutorialCompleted=true)}}
        rule.waitUntil(15_000){rule.onAllNodesWithContentDescription("搜索会话与消息").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithContentDescription("搜索会话与消息").performClick()
        query("Ancient needle");waitText("找到 1 条");select(ancient);waitText(ancient)
        rule.onNodeWithText(ancient,substring=true).assertIsDisplayed()
        rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).onFirst().performScrollToIndex(20)
        rule.waitForIdle();val list=actualListState()
        val adjustment=rule.runOnIdle{rule.activity.lifecycleScope.launch{list.scrollToItem(20,17)}}
        awaitVm{adjustment.isCompleted};rule.waitForIdle()
        assertEquals("Synthetic actual LazyList must retain a nonzero offset",17,list.firstVisibleItemScrollOffset)
        val key=rule.runOnIdle{list.layoutInfo.visibleItemsInfo.first().key as String}
        val offset=rule.runOnIdle{list.firstVisibleItemScrollOffset}
        assertNotEquals("m0",key)
        awaitVm{runBlocking{app.chatRepository.getScrollPosition("s")}?.let{it.anchorMessageId==key && it.scrollOffset==offset}==true}
        hierarchy("actual-nav-offset17-before-restore");note("actual Nav3 before restore key=$key offset=$offset")
        restoration.emulateSavedInstanceStateRestore();effectDispatcher.scheduler.runCurrent()
        rule.waitUntil(15_000){rule.onAllNodesWithContentDescription("搜索此会话").fetchSemanticsNodes().isNotEmpty() && rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).fetchSemanticsNodes().isNotEmpty()}
        rule.waitForIdle();effectDispatcher.scheduler.runCurrent()
        // Observe the existing real route VM; never create a replacement ViewModel.
        val routeVm=rule.runOnIdle {
            val store=rule.activity.viewModelStore
            val field=store.javaClass.declaredFields.single{java.util.Map::class.java.isAssignableFrom(it.type)}.apply{isAccessible=true}
            val instances=field.get(store) as Map<*,*>
            requireNotNull(instances["s"] as? ChatViewModel){"Actual route ViewModel not found, keys=${instances.keys}"}
        }
        assertEquals("s",routeVm.session.value?.id)
        val pageGate=ChatViewModel::class.java.getDeclaredField("messagePageMutex").apply{isAccessible=true}.get(routeVm) as Mutex
        val barriers=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        try {
            // The route first reads its fallback/bookmark. Drive that real storage boundary,
            // then the real page mutex, instead of treating a virtual500ms as IO completion.
            val read=barriers.async{app.chatRepository.getScrollPosition("s")}
            awaitVm{read.isCompleted};runBlocking{read.await()}
            effectDispatcher.scheduler.runCurrent();rule.waitForIdle()
            val page=barriers.async{pageGate.withLock{Unit}}
            awaitVm{page.isCompleted};runBlocking{page.await()}
            effectDispatcher.scheduler.runCurrent()
            awaitVm{!routeVm.messagePageLoading.value};rule.waitForIdle()
        }finally{barriers.cancel()}
        hierarchy("actual-nav-offset17-after-restore")
        assertEquals("Actual restored Home search route must retain later bookmark",key,actualListState().layoutInfo.visibleItemsInfo.first().key)
        assertEquals(offset,actualListState().firstVisibleItemScrollOffset)
        rule.onNodeWithContentDescription("返回").performClick()
        rule.waitUntil(15_000){rule.onAllNodesWithContentDescription("搜索会话与消息").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithContentDescription("搜索会话与消息").performClick();query("Second beacon");waitText("找到 1 条");select(beacon);waitText(beacon)
        rule.onNodeWithText(beacon,substring=true).assertIsDisplayed()
        rule.onNodeWithContentDescription("返回").performClick()
        rule.waitUntil(15_000){rule.onAllNodesWithContentDescription("搜索会话与消息").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithContentDescription("搜索会话与消息").performClick();query("OtherOnly");waitText("找到 1 条");select("OtherOnly secret");waitText("OtherOnly secret")
        rule.onNodeWithText("OtherOnly secret",substring=true).assertIsDisplayed()
        hierarchy("actual-new-session-entry");assertEquals(original,messageBytes());confirmDraft()
    }

    private data class FailedReader(
        val route: ReviewRoute,
        val vm: ChatViewModel,
        val state: LazyListState,
        val firstBefore: String,
        val lastBefore: String,
        val bookmarkFile: File,
        val bookmarkBytes: ByteArray,
        val captureSequence: Long,
        val messagesBefore: Map<String, String>
    )

    /** Real Home search -> real initial VM page -> stale result -> strict fallback IO failure.
     * The actual page mutex only orders the synthetic fault after healthy initial loading;
     * it does not replace a production callback, locator, repository or state flag.
     */
    private fun doubleFailureReader(): FailedReader {
        val anchor = File(files, "entities/chat_messages/s_m150.json")
        val originalAnchor = anchor.readBytes()
        val messagesBefore = messageBytes()
        val bookmark = File(files, "entities/chat_scroll_positions/s.json")
        assertTrue("Synthetic persisted bookmark must already exist", bookmark.isFile)
        val bookmarkBytes = bookmark.readBytes()
        var gate: Mutex? = null
        var held = false
        val route = homeFailureRoute(beforeChatCompose = { vm ->
            gate = ChatViewModel::class.java.getDeclaredField("messagePageMutex")
                .apply { isAccessible = true }.get(vm) as Mutex
            check(requireNotNull(gate).tryLock()) { "Actual search page gate was unexpectedly occupied" }
            held = true
        }) {
            runBlocking { app.chatRepository.deleteMessage("m0", "s") }
        }
        try {
            rule.onNodeWithContentDescription("搜索会话与消息").performClick()
            query("Ancient needle"); waitText("找到 1 条"); select(ancient)
            awaitVm {
                route.chat()?.let { it.initialMessageLoadCompleted.value && it.messages.value.isNotEmpty() } == true
            }
            rule.waitForIdle()
            val vm = requireNotNull(route.chat())
            val captureSequence = actualCaptureSequence(vm)
            // Observe the actual stable list before the recovery-only accessibility
            // action is installed. The same remembered LazyListState remains live.
            val state = actualListState()
            val first = vm.messages.value.first().id
            val last = vm.messages.value.last().id
            assertTrue("Fixture must have real unloaded older messages", vm.hasOlderMessages.value)
            assertTrue("Fixture must have real unloaded newer messages", vm.hasNewerMessages.value)
            assertTrue("Initial healthy page must contain original anchor", vm.messages.value.any { it.id == "m150" })
            note("stage=healthy-initial-window; first=$first; last=$last; original=m150/13; actual-search-mutex-held=true")
            anchor.writeText("{invalid synthetic saved anchor")
            requireNotNull(gate).unlock(); held = false
            awaitVm {
                !vm.messagePageLoading.value &&
                    ShadowToast.getTextOfLatestToast()?.toString()?.contains("原阅读位置已保留") == true
            }
            // Remove the temporary fault before ordinary reading checks. This is not
            // a test of permanent corrupt storage; the terminal Screen gate is the subject.
            anchor.writeBytes(originalAnchor)
            effectDispatcher.scheduler.runCurrent(); rule.waitForIdle()
            val toast = ShadowToast.getTextOfLatestToast()?.toString().orEmpty()
            assertTrue("Must reach the actual failed-target branch", toast.contains("无法定位"))
            assertTrue("Must reach the actual unconfirmed-fallback branch", toast.contains("原阅读位置已保留"))
            assertUnpublishedBookmark(vm, captureSequence, bookmark, bookmarkBytes)
            note("stage=double-failure-ended; toast=$toast; first=${vm.messages.value.first().id}; last=${vm.messages.value.last().id}; key=${state.layoutInfo.visibleItemsInfo.firstOrNull()?.key}; offset=${state.firstVisibleItemScrollOffset}; bookmark-exact=true; fault-removed=true")
            confirmDraft()
            return FailedReader(route, vm, state, first, last, bookmark, bookmarkBytes, captureSequence, messagesBefore)
        } finally {
            if (held) requireNotNull(gate).unlock()
            anchor.writeBytes(originalAnchor)
        }
    }

    private fun actualCaptureSequence(vm: ChatViewModel): Long =
        (ChatViewModel::class.java.getDeclaredField("scrollPositionSaveSequence")
            .apply { isAccessible = true }.get(vm) as java.util.concurrent.atomic.AtomicLong).get()

    private fun assertUnpublishedBookmark(vm: ChatViewModel, sequence: Long, file: File, bytes: ByteArray) {
        // Drain the actual caller effects/disposal first. Production increments this
        // AtomicLong synchronously BEFORE applicationScope.launch for every write.
        // Unchanged generation therefore proves no writer was published, including
        // one which has not yet started on IO. Never join unrelated long-lived jobs.
        rule.waitForIdle(); effectDispatcher.scheduler.runCurrent(); rule.waitForIdle()
        assertEquals("Passive failed-search viewport must not even publish a bookmark writer", sequence, actualCaptureSequence(vm))
        assertArrayEquals("No writer published: durable original bookmark bytes remain exact", bytes, file.readBytes())
    }

    private fun assertUnpublishedBookmark(reader: FailedReader) =
        assertUnpublishedBookmark(reader.vm, reader.captureSequence, reader.bookmarkFile, reader.bookmarkBytes)

    private fun observableWithinBudget(condition: suspend () -> Boolean): Boolean = readWithoutBlockingMain {
        withTimeoutOrNull(12_000) {
            while (!condition()) delay(10)
            true
        } == true
    }

    private fun assertPreservedRecords(reader: FailedReader) {
        assertEquals("Only the deliberately removed stale target may differ", reader.messagesBefore - "s_m0.json", messageBytes())
        confirmDraft()
        rule.onNodeWithContentDescription("发送").assertIsNotEnabled()
    }

    private fun assertRealNewReadingSaved(reader: FailedReader) {
        effectDispatcher.scheduler.runCurrent(); rule.waitForIdle()
        val key = reader.state.layoutInfo.visibleItemsInfo.first().key as String
        val offset = reader.state.firstVisibleItemScrollOffset
        assertNotEquals("Fixture action must select a genuinely different reader anchor", "m150", key)
        val saved = observableWithinBudget {
            app.chatRepository.getScrollPosition("s")?.let {
                it.anchorMessageId == key && it.scrollOffset == offset && it.capturedAt > 1L
            } == true
        }
        if (!saved) {
            val actual = readWithoutBlockingMain { app.chatRepository.getScrollPosition("s") }
            note("FAIL diagnostic expected=$key/$offset; actual=$actual; captureSequence=${actualCaptureSequence(reader.vm)}; initialSequence=${reader.captureSequence}; finalVisibleKey=${reader.state.layoutInfo.visibleItemsInfo.firstOrNull()?.key}; finalOffset=${reader.state.firstVisibleItemScrollOffset}; first=${reader.vm.messages.value.firstOrNull()?.id}; last=${reader.vm.messages.value.lastOrNull()?.id}; loading=${reader.vm.messagePageLoading.value}; scrolling=${reader.state.isScrollInProgress}")
            hierarchy("failed-save-observation")
        }
        assertTrue("Actual Screen must persist the new user reading position after failed search", saved)
        note("stage=user-reading-saved; key=$key; offset=$offset; real-screen-effect=true")
    }

    @Test fun doubleFailureResumesBoundaryPagingWithoutPassiveBookmarkOverwrite() {
        val reader = doubleFailureReader()
        // The real list is at its initial first row. Drive the existing production
        // 200ms debounce without real sleep or a direct VM paging call.
        assertTrue("Fixture must reach the real older-page threshold", reader.state.firstVisibleItemIndex <= 2)
        rule.mainClock.advanceTimeBy(250); rule.waitForIdle()
        assertTrue("After both failures, ordinary older paging must resume without another search", observableWithinBudget {
            !reader.vm.messagePageLoading.value && reader.vm.messages.value.first().id != reader.firstBefore
        })
        assertUnpublishedBookmark(reader)
        note("stage=older-boundary-paged; oldFirst=${reader.firstBefore}; newFirst=${reader.vm.messages.value.first().id}; bookmark-exact=true")
        val last = reader.vm.messages.value.last().id
        rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).onFirst()
            .performScrollToIndex(reader.vm.messages.value.lastIndex)
        rule.mainClock.advanceTimeBy(250); rule.waitForIdle()
        assertTrue("Ordinary newer paging must also resume at the actual opposite boundary", observableWithinBudget {
            !reader.vm.messagePageLoading.value && reader.vm.messages.value.last().id != last
        })
        assertPreservedRecords(reader)
        note("PASS both real boundary paging directions resume; passive original bookmark, all other message bytes, both drafts and send admission retained")
    }

    @Test fun doubleFailureManualReadingPersistsTheNewViewport() {
        val reader = doubleFailureReader()
        val before = reader.state.layoutInfo.visibleItemsInfo.first().key to reader.state.firstVisibleItemScrollOffset
        rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).onFirst()
            .performTouchInput { swipeUp(durationMillis = 600) }
        rule.waitForIdle()
        val after = reader.state.layoutInfo.visibleItemsInfo.first().key to reader.state.firstVisibleItemScrollOffset
        assertNotEquals("Actual touch scroll must move the visible viewport", before, after)
        assertRealNewReadingSaved(reader)
        assertPreservedRecords(reader)
        note("PASS actual touch reading after double failure saves its real new key/offset; message bytes/drafts/send gate retained")
    }

    @Test fun doubleFailureAccessibilityReadingPersistsTheNewViewport() {
        val reader = doubleFailureReader()
        rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).onFirst()
            .performScrollToIndex(20)
        assertRealNewReadingSaved(reader)
        assertPreservedRecords(reader)
        note("PASS actual accessibility ScrollToIndex after double failure persists the real viewport, without relying on observing a long drag")
    }

    @Test fun doubleFailureLeavingWithoutReadingPreservesTheOriginalBookmark() {
        val reader = doubleFailureReader()
        rule.mainClock.advanceTimeBy(250); rule.waitForIdle()
        assertUnpublishedBookmark(reader)
        reader.route.leave(); rule.waitForIdle(); effectDispatcher.scheduler.runCurrent()
        assertUnpublishedBookmark(reader)
        assertEquals(reader.messagesBefore - "s_m0.json", messageBytes()); confirmDraft()
        note("PASS no new reading choice: actual route disposal preserves original bookmark bytes, all other messages and both drafts")
    }

    @Test fun doubleFailureDefaultAccessibilityScrollBySavesTheReaderPosition() {
        val reader = doubleFailureReader()
        rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).onFirst()
            .performSemanticsAction(SemanticsActions.ScrollBy) { action -> action(0f, 240f) }
        effectDispatcher.scheduler.runCurrent(); rule.waitForIdle()
        assertRealNewReadingSaved(reader)
        assertPreservedRecords(reader)
        note("PASS default Foundation accessibility ScrollBy uses the real list and resumes actual bookmark persistence")
    }

    @Test fun doubleFailureExplicitBottomControlSavesTheReaderPosition() {
        val reader = doubleFailureReader()
        rule.onNodeWithContentDescription("跳到底部").performClick()
        effectDispatcher.scheduler.runCurrent(); rule.waitForIdle()
        assertRealNewReadingSaved(reader)
        assertPreservedRecords(reader)
        note("PASS existing actual bottom control confirms explicit reading, all non-bookmark records and drafts retained")
    }

    @Test fun pendingExplicitReadingCannotConsumeAReplacementSearch() {
        val reader = doubleFailureReader()
        val mutator = foundationObject(listOf(reader.state)) { it.javaClass.name == "androidx.compose.foundation.MutatorMutex" }
        val gate = requireNotNull(field(mutator, "mutex")) as Mutex
        check(gate.tryLock()) { "Actual scroll mutex was unexpectedly occupied" }
        var held = true
        try {
            rule.onNodeWithContentDescription("跳到底部").performClick()
            effectDispatcher.scheduler.runCurrent(); rule.waitForIdle()
            awaitVm { activeMutationJob(mutator)?.isActive == true }
            val oldReading = requireNotNull(activeMutationJob(mutator))
            assertFalse(reader.state.isScrollInProgress)
            assertUnpublishedBookmark(reader)
            note("stage=actual-bottom-control-awaiting-real-scroll-mutex; oldReadingActive=true; unconfirmed-bookmark-unpublished=true")
            searchHere("Second beacon"); select(beacon)
            awaitVm { reader.vm.messages.value.any { it.id == "m5" } && oldReading.isCancelled }
            assertUnpublishedBookmark(reader)
            note("stage=replacement-search-loaded; target=m5; oldReadingCancelled=true; old-bookmark-still-unpublished=true")
            gate.unlock(); held = false
            awaitVm { reader.state.layoutInfo.visibleItemsInfo.any { it.key == "m5" } && !reader.vm.messagePageLoading.value }
            rule.waitForIdle()
            assertTrue(oldReading.isCancelled)
            rule.onNodeWithText(beacon, substring = true).assertIsDisplayed()
            assertRealNewReadingSaved(reader)
            assertPreservedRecords(reader)
            note("PASS actual suspended bottom-control navigation is cancelled by replacement search; late old reader cannot consume target or overwrite the located bookmark")
        } finally {
            if (held) gate.unlock()
        }
    }

    private fun openSyntheticMemorySource(reader: FailedReader) {
        rule.onNodeWithContentDescription("会话设置").performClick()
        rule.onNode(hasText("长期记忆") and hasClickAction()).performClick()
        rule.waitForIdle()
        awaitVm { !reader.vm.longTermMemoryUiState.value.loading }
        @Suppress("UNCHECKED_CAST")
        val projected = ChatViewModel::class.java.getDeclaredField("_longTermMemoryUiState")
            .apply { isAccessible = true }.get(reader.vm) as MutableStateFlow<com.example.chatbar.ui.chat.LongTermMemoryUiState>
        // Synthetic UI input only; navigation below still invokes the real Screen
        // callback, real VM loadSourceTurnWindow and real repository/message index.
        rule.runOnUiThread {
            projected.value = com.example.chatbar.ui.chat.LongTermMemoryUiState(
                nodes = listOf(MemoryNode(id = "synthetic-source-node", sessionId = "s", tier = MemoryTier.EPISODE,
                    sourceTurnIds = listOf("turn-2"), content = "Synthetic source link", author = MemoryAuthor.USER, createdAt = 1)),
                memoryState = MemorySessionState(sessionId = "s", staleSourcesByNodeId = mapOf("synthetic-source-node" to listOf("turn-2")))
            )
        }
        rule.onNode(hasText("近期流程") and hasClickAction()).performClick()
        waitText("跳转来源")
        note("stage=real-settings-source-link-ready; synthetic-memory-UI-projection=true; callback/VM/repository-not-replaced=true")
    }


    private fun reopenFromHomeAndVerifyReading(reader: FailedReader) {
        val saved = requireNotNull(readWithoutBlockingMain { app.chatRepository.getScrollPosition("s") })
        rule.onNodeWithContentDescription("返回").performClick()
        rule.waitUntil(15_000) { rule.onAllNodesWithContentDescription("搜索会话与消息").fetchSemanticsNodes().isNotEmpty() }
        rule.onNode(hasText("Neutral session") and hasClickAction()).performClick()
        awaitVm { reader.route.chat()?.let { it !== reader.vm && it.initialMessageLoadCompleted.value && it.messages.value.isNotEmpty() } == true }
        rule.waitForIdle()
        val reopened = actualListState()
        awaitVm { reopened.layoutInfo.visibleItemsInfo.firstOrNull()?.key == saved.anchorMessageId && reopened.firstVisibleItemScrollOffset == saved.scrollOffset }
        assertEquals(saved.anchorMessageId, reopened.layoutInfo.visibleItemsInfo.first().key)
        assertEquals(saved.scrollOffset, reopened.firstVisibleItemScrollOffset)
        assertEquals(reader.messagesBefore - "s_m0.json", messageBytes()); confirmDraft()
        rule.onNodeWithContentDescription("发送").assertIsNotEnabled()
        note("stage=real-toolbar-back-and-Home-session-reopen; newVM=true; key=${saved.anchorMessageId}; offset=${saved.scrollOffset}; all-message-bytes-and-drafts-retained=true; not-process-restart")
    }

    @Test fun doubleFailureActualSourceControlLoadsAndSavesItsRealViewport() {
        val reader = doubleFailureReader()
        openSyntheticMemorySource(reader)
        rule.onNodeWithText("跳转来源").performClick()
        effectDispatcher.scheduler.runCurrent(); rule.waitForIdle()
        awaitVm { reader.state.layoutInfo.visibleItemsInfo.any { it.key == "m4" } }
        assertRealNewReadingSaved(reader)
        assertPreservedRecords(reader)
        reopenFromHomeAndVerifyReading(reader)
        note("PASS real settings source control loads turn-2 from actual message repository and persists its actually visible reading position; memory UI input synthetic, memory-service generation not claimed")
    }

    @Test fun pendingActualSourceControlCannotReplaceANewerSearchViewport() {
        val reader = doubleFailureReader()
        openSyntheticMemorySource(reader)
        val mutator = foundationObject(listOf(reader.state)) { it.javaClass.name == "androidx.compose.foundation.MutatorMutex" }
        val gate = requireNotNull(field(mutator, "mutex")) as Mutex
        check(gate.tryLock())
        var held = true
        try {
            rule.onNodeWithText("跳转来源").performClick()
            effectDispatcher.scheduler.runCurrent(); rule.waitForIdle()
            awaitVm { activeMutationJob(mutator)?.isActive == true && reader.vm.messages.value.any { it.id == "m4" } }
            val oldSourceReading = requireNotNull(activeMutationJob(mutator))
            assertUnpublishedBookmark(reader)
            note("stage=actual-source-window-loaded-scroll-suspended; source=m4; oldJobActive=true; bookmark-unpublished=true")
            searchHere("Ordinary line 329"); select("Ordinary line 329")
            awaitVm { reader.vm.messages.value.any { it.id == "m329" } && oldSourceReading.isCancelled }
            assertUnpublishedBookmark(reader)
            gate.unlock(); held = false
            awaitVm { reader.state.layoutInfo.visibleItemsInfo.any { it.key == "m329" } && !reader.vm.messagePageLoading.value }
            rule.waitForIdle()
            assertTrue(oldSourceReading.isCancelled)
            rule.onNodeWithText("Ordinary line 329", substring = true).assertIsDisplayed()
            assertRealNewReadingSaved(reader)
            assertPreservedRecords(reader)
            note("PASS actual source-window navigation suspended at real scroll mutex is cancelled by replacement search; m329 remains visible and its real reader position is durable; synthetic memory UI projection only")
        } finally {
            if (held) gate.unlock()
        }
    }

}
