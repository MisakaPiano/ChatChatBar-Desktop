package com.example.chatbar.desktop

import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.*
import com.example.chatbar.data.repository.*
import com.example.chatbar.domain.model.*
import com.example.chatbar.domain.voice.*
import com.example.chatbar.domain.chat.StreamEvent
import com.example.chatbar.desktop.security.*
import java.nio.file.Files
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.*
import okio.Buffer
import kotlinx.serialization.json.*
import com.example.chatbar.domain.chat.ChatApiMessage
import kotlin.test.*

class DesktopFishGenerationTest {
    @Test fun `late whole and segment audio refuse changed deleted or missing source version after network admission`() = runBlocking {
        for (whole in listOf(false, true)) for (change in listOf("CONTENT", "MESSAGE", "SESSION", "VERSION", "NARRATIVE_MODE", "ACTION_FORMAT")) Fixture().use { f ->
            f.seed(if (whole) "Whole message narration" else "<n=\"Alice\"/>[hello]()")
            if (whole) f.settings.updateAppSettings { it.copy(assistantSegmentedBubblesEnabled = false) }
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            f.server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    entered.countDown()
                    check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    return f.audio()
                }
            }
            try {
                val batch = f.coordinator.generateWhole(f.session.id, f.message.id, "alice")
                withContext(Dispatchers.IO) { check(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
                val current = checkNotNull(f.chats.getMessage(f.message.id, f.session.id))
                when (change) {
                    "CONTENT" -> f.chats.updateMessage(current.copy(content = "Explicitly changed after request"))
                    "MESSAGE" -> f.chats.deleteMessage(current.id, current.sessionId)
                    "SESSION" -> f.chats.deleteSession(current.sessionId)
                    "VERSION" -> f.chats.updateMessage(current.copy(alternatives = emptyList(), alternativeVersionIds = emptyList(),
                        currentAlternativeVersionId = "different-retained-version"))
                    "NARRATIVE_MODE" -> f.chats.updateMessage(current.copy(narrativeMode = ChatNarrativeMode.ADVANCE))
                    "ACTION_FORMAT" -> f.chats.updateMessage(current.copy(actionOptionsFormat = ActionOptionsFormat("<next>", "</next>", "Next")))
                }
                release.countDown(); f.done(batch)
                assertTrue(f.voices.listForSession(f.session.id).isEmpty(), "whole=$whole change=$change")
                assertEquals(VoiceGenerationPhase.FAILED, f.coordinator.batches.value.single { it.id == batch }.phase)
                val generated = f.root.resolve("audio/generated")
                if (Files.exists(generated)) Files.walk(generated).use { paths ->
                    assertEquals(0L, paths.filter { it.fileName.toString().endsWith(".mp3") }.count())
                }
            } finally { release.countDown() }
        }
    }

    @Test fun `changing only the next reply mode preserves old message audio generation`() = runBlocking {
        Fixture().use { f ->
            f.seed()
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            f.server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); return f.audio()
                }
            }
            try {
                val batch = f.coordinator.generateWhole(f.session.id, f.message.id, "alice")
                withContext(Dispatchers.IO) { check(entered.await(5, TimeUnit.SECONDS)) }
                f.chats.setNarrativeMode(f.session.id, ChatNarrativeMode.ADVANCE)
                release.countDown()
                withTimeout(8000) { while (f.voices.listForSession(f.session.id).isEmpty()) delay(10) }
                assertEquals(ChatNarrativeMode.FOCUS, f.chats.getMessage(f.message.id, f.session.id)!!.narrativeMode)
                assertEquals(ChatNarrativeMode.ADVANCE, f.chats.getSession(f.session.id)!!.narrativeMode)
                assertEquals(1, f.server.requestCount)
                assertFalse(f.coordinator.batches.value.any { it.id == batch && it.phase == VoiceGenerationPhase.FAILED })
            } finally { release.countDown() }
        }
    }

    @Test fun `short source publication lock serializes rewrite deletion and session retirement without network ownership`() = runBlocking {
        for (change in listOf("CONTENT", "MESSAGE", "SESSION")) Fixture().use { f ->
            f.seed()
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            val attempted = CompletableDeferred<Unit>()
            val publication = async {
                f.chats.withLockedMessageSnapshot(f.session.id, f.message.id) { current ->
                    entered.complete(Unit); release.await(); assertEquals(f.message.content, current.content)
                }
            }
            entered.await()
            val mutation = async {
                attempted.complete(Unit)
                when (change) {
                    "CONTENT" -> f.chats.updateMessage(f.message.copy(content = "Changed"))
                    "MESSAGE" -> f.chats.deleteMessage(f.message.id, f.session.id)
                    "SESSION" -> f.chats.deleteSession(f.session.id)
                }
            }
            try {
                attempted.await(); yield(); assertFalse(mutation.isCompleted)
                release.complete(Unit); publication.await(); mutation.await()
                if (change != "CONTENT") {
                    var called = false
                    assertFails { f.chats.withLockedMessageSnapshot(f.session.id, f.message.id) { called = true } }
                    assertFalse(called)
                }
            } finally { release.complete(Unit); publication.cancelAndJoin(); mutation.cancelAndJoin() }
        }
    }
    @Test fun `task center observes real batches and cancels only the selected waiting voice batch`() = runBlocking {
        Fixture().use { f ->
            f.seed()
            val second = ChatSession.create("card", "synthetic").copy(audiobookModeEnabled = true)
            f.chats.createSession(second)
            val message = ChatMessage.create(second.id, MessageRole.ASSISTANT, f.message.content)
            f.chats.addMessage(message)
            val persistedSecond = assertNotNull(f.chats.getMessage(message.id, second.id))
            val center = DesktopTaskCenter(); center.watchFish(f.coordinator)
            try {
                repeat(2) { f.server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "60")) }
                val firstId = f.coordinator.generateWhole(f.session.id, f.message.id)
                val secondId = f.coordinator.generateWhole(second.id, message.id)
                withTimeout(8000) { f.coordinator.batches.first { it.count { batch -> batch.retryNotice != null } == 2 } }
                val rows = withTimeout(5000) { center.state.first { it.rows.size == 2 && it.rows.all { row -> row.phase == DesktopWorkPhase.WAITING } } }.rows
                val selected = rows.single { it.target?.sessionId == f.session.id }
                assertEquals("voice/$firstId", selected.id); assertEquals(f.message.id, selected.target!!.subjectId)
                assertTrue(center.requestStop(selected.id))
                withTimeout(5000) { f.coordinator.batches.first { it.any { batch -> batch.id == firstId && batch.phase == VoiceGenerationPhase.CANCELLED } } }
                assertNotEquals(VoiceGenerationPhase.CANCELLED, f.coordinator.batches.value.single { it.id == secondId }.phase)
                assertEquals(2, f.server.requestCount); assertTrue(f.voices.listForSession(f.session.id).isEmpty())
                assertEquals(persistedSecond, f.chats.getMessage(message.id, second.id))
            } finally { center.closeAndDrain() }
        }
    }
    private class Fixture(
        operationGate: com.example.chatbar.data.operation.AppDataOperationGate = com.example.chatbar.data.operation.NoOpAppDataOperationGate,
        credentialsOverride: DesktopFishAudioCredentials? = null,
        diagnostics: DesktopTransportDiagnosticsOwner? = null,
        offlineClient: OkHttpClient? = null,
    ) : AutoCloseable {
        val root = Files.createTempDirectory("s4-generation-")
        val storage = JsonFileStorage(root)
        val chats = ChatRepository(storage); val characters = CharacterRepository(storage)
        val settings = SettingsRepository(storage); val models = ModelRepository(storage)
        val voices = VoiceMessageRepository(storage, strictReads = true)
        val store = DesktopVoiceAudioStore(root)
        val output = PreviewOutputFake(); val playback = DesktopVoicePlayback(store, output)
        val credentials = credentialsOverride ?: DesktopFishAudioCredentials(InMemoryDesktopSecretStore()).also { it.save("synthetic-only") }
        private val mock = lazy { MockWebServer().also { it.start() } }
        val server by mock
        val transport = DesktopFishVoiceTransport(credentials, store, offlineClient ?: OkHttpClient(),
            if (offlineClient == null) server.url("/").toString().trimEnd('/') else "https://synthetic.invalid",
            today = { LocalDate.of(2026, 10, 19) }, diagnostics = diagnostics)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var textCalls = 0; var rewrite = false
        var textReply: (FishVoiceTextTask, List<ChatApiMessage>) -> String = { task, messages ->
            val raw = messages.last().content.jsonPrimitive.content.lineSequence().filter { it.isNotBlank() }.last()
            val inputs = Json.parseToJsonElement(raw).jsonArray
            buildJsonObject { put("segments", buildJsonArray { inputs.forEach { input -> add(buildJsonObject {
                put("id", input.jsonObject["id"]!!)
                put(if (task == FishVoiceTextTask.TRANSLATE) "translatedText" else "ttsText",
                    (if (rewrite) "changed " else "") + input.jsonObject["text"]!!.jsonPrimitive.content)
            }) } }) }.toString()
        }
        val tags = FishAudioTagService(FishVoiceTextGateway { task, messages, _, _ ->
            textCalls++
            flowOf(StreamEvent.Delta(textReply(task, messages)), StreamEvent.Done)
        })
        val resolver = EffectiveModelResolver(models, settings, object : PresetModelCatalogSource {
            override val catalog = PresetModelCatalog(); override val modelCatalogVersion: Int? = null
        })
        val coordinator = DesktopFishGenerationCoordinator(scope, chats, characters, settings, voices,
            credentials, transport, tags, resolver, store, playback, operationGate)
        lateinit var session: ChatSession
        lateinit var message: ChatMessage
        suspend fun seed(content: String = "<n=\"Alice\"/>[hello]()") {
            characters.save(CharacterCard(id = "card", name = "synthetic", characters = listOf(CharacterInfo(
                id = "alice", name = "Alice", fishAudioVoice = FishAudioVoiceBinding(referenceId = "reference", title = "snapshot"))), createdAt = 1, updatedAt = 1))
            session = ChatSession.create("card", "synthetic").copy(audiobookModeEnabled = true)
            chats.createSession(session)
            message = ChatMessage("message", session.id, MessageRole.ASSISTANT, content, createdAt = 1, updatedAt = 1)
            chats.addMessage(message)
        }
        fun audio() = MockResponse().setHeader("Content-Type", "audio/mpeg").setBody(Buffer().write(fishPreviewMp3()))
        suspend fun done(id: String) = withTimeout(8000) {
            while (coordinator.batches.value.any { it.id == id && it.phase !in setOf(VoiceGenerationPhase.FAILED, VoiceGenerationPhase.CANCELLED) }) delay(10)
        }
        override fun close() { runBlocking { coordinator.closeAndDrain(); transport.closeAndDrain(); playback.closeAndDrain(); scope.cancel() }; if (mock.isInitialized()) server.shutdown() }
    }

    @Test fun `whole fills missing anchors repeated single keeps takes and restart preserves snapshots`() = runBlocking {
        Fixture().use { f ->
            f.seed(); repeat(2) { f.server.enqueue(f.audio()) }
            val first = f.coordinator.generateWhole(f.session.id, f.message.id); f.done(first)
            assertEquals(1, f.voices.listForCurrentVersion(f.message).size)
            val skip = f.coordinator.generateWhole(f.session.id, f.message.id); f.done(skip)
            assertEquals(1, f.server.requestCount)
            val single = f.coordinator.generateSingle(f.session.id, f.message.id, 0); f.done(single)
            assertEquals(2, f.voices.listForCurrentVersion(f.message).size)
            assertEquals(0, f.textCalls); assertEquals(0, f.output.plays)
            val request = f.server.takeRequest(1, TimeUnit.SECONDS)!!
            assertEquals("s3-pro-free", request.getHeader("model")); assertTrue(request.body.readUtf8().contains("\"reference_id\":\"reference\""))
            assertEquals(2, VoiceMessageRepository(JsonFileStorage(f.root), strictReads = true).listForSession(f.session.id).size)
        }
    }

    @Test fun `temporary rejection exhausts bounded retries keeps successes and suppresses autoplay`() = runBlocking {
        Fixture().use { f ->
            f.seed("<n=\"Alice\"/>[one]()\n[two]()")
            f.server.enqueue(f.audio())
            repeat(3) { f.server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0")) }
            f.coordinator.setForegroundSession(f.session.id)
            val id = f.coordinator.generateWhole(f.session.id, f.message.id); f.done(id)
            assertEquals(VoiceGenerationPhase.FAILED, f.coordinator.batches.value.single().phase)
            assertEquals(1, f.voices.listForSession(f.session.id).size)
            assertEquals(4, f.server.requestCount); assertEquals(0, f.output.plays)
            assertEquals(2, f.coordinator.batches.value.single().rejectedRetryCount)
            assertNull(f.coordinator.batches.value.single().retryNotice)
        }
    }

    @Test fun `cancellation drains body and cannot resurrect a deleted message`() = runBlocking {
        Fixture().use { f ->
            f.seed()
            // QueueDispatcher.peek exposes throttle policy while reading the POST as well.
            // Select throttling only after the complete request has reached dispatch instead.
            f.server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest) = f.audio().throttleBody(1, 1, TimeUnit.SECONDS)
            }
            f.coordinator.generateWhole(f.session.id, f.message.id)
            withTimeout(3000) {
                while (f.server.requestCount == 0) {
                    assertFalse(f.coordinator.batches.value.any { it.phase == VoiceGenerationPhase.FAILED },
                        f.coordinator.batches.value.map { it.errors }.toString())
                    delay(10)
                }
            }
            assertNotNull(f.server.takeRequest(0, TimeUnit.SECONDS))
            withTimeout(3000) { while (f.coordinator.batches.value.none { it.receivedBytes > 0 }) delay(10) }
            withTimeout(5000) { f.coordinator.cancelAndJoinForMessage(f.session.id, f.message.id) }
            f.chats.deleteMessage(f.message.id, f.session.id)
            assertTrue(f.voices.listForSession(f.session.id).isEmpty())
            Files.walk(f.root).use { files -> assertEquals(0, files.filter { it.toString().endsWith(".mp3") || it.toString().endsWith(".part") }.count()) }
            assertEquals(1, f.server.requestCount)
        }
    }

    @Test fun `cancelled retrying batch clears pending notice without replay or audio publication`() = runBlocking {
        Fixture().use { f ->
            f.seed()
            f.server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "60"))
            f.coordinator.generateWhole(f.session.id, f.message.id)
            withTimeout(5000) { while (f.coordinator.batches.value.none { it.retryNotice != null }) delay(10) }
            f.coordinator.cancelAndJoinForMessage(f.session.id, f.message.id)
            val batch = f.coordinator.batches.value.single()
            assertEquals(VoiceGenerationPhase.CANCELLED, batch.phase)
            assertNull(batch.retryNotice)
            assertEquals(1, batch.rejectedRetryCount)
            assertEquals(1, f.server.requestCount)
            assertTrue(f.voices.listForSession(f.session.id).isEmpty())
        }
    }

    @Test fun `replacement failure preserves old recording and success replaces only its artifact`() = runBlocking {
        Fixture().use { f ->
            f.seed(); f.server.enqueue(f.audio())
            f.done(f.coordinator.generateWhole(f.session.id, f.message.id))
            val old = f.voices.listForSession(f.session.id).single()
            f.server.enqueue(MockResponse().setResponseCode(401).setBody("synthetic-secret-response"))
            f.done(f.coordinator.regenerate(old.id, "hello"))
            assertEquals(old, f.voices.get(old.id)); assertTrue(Files.exists(java.nio.file.Path.of(old.audioPath)))
            f.coordinator.dismiss(f.coordinator.batches.value.single().id)
            f.server.enqueue(f.audio()); f.done(f.coordinator.regenerate(old.id, "hello"))
            val replacement = assertNotNull(f.voices.get(old.id))
            assertNotEquals(old.audioPath, replacement.audioPath); assertFalse(Files.exists(java.nio.file.Path.of(old.audioPath)))
            assertEquals(1, f.voices.listForSession(f.session.id).size)
        }
    }

    @Test fun `unknown legacy unpriced and retired models never send requests`() = runBlocking {
        Fixture().use { f ->
            f.seed()
            for (model in listOf("", "missing", "s2.1-pro-free")) {
                f.settings.updateAppSettings { it.copy(fishAudioTtsModelId = model) }
                f.done(f.coordinator.generateWhole(f.session.id, f.message.id))
            }
            val expired = DesktopFishVoiceTransport(f.credentials, f.store, OkHttpClient(), f.server.url("/").toString(),
                today = { LocalDate.of(2027, 1, 1) })
            try { assertFails { expired.synthesize("s1", "reference", "hi", f.session.id, "expired") } }
            finally { expired.closeAndDrain() }
            assertEquals(0, f.server.requestCount); assertEquals(0, f.textCalls)
        }
    }
    private suspend fun jointHandoff(mode: String) {
        val accounts = DesktopAccountStore(InMemoryDesktopSecretStore())
        val first = accounts.saveAccount(DesktopAccountService.FISH, null, "A", "Fish", "", "synthetic-original")
        val second = accounts.saveAccount(DesktopAccountService.FISH, null, "B", "Fish", "", "synthetic-new")
        accounts.select(DesktopAccountService.FISH, first)
        val previous = CompletableDeferred<Job>()
        val resumed = CompletableDeferred<Job>()
        val stages = AtomicInteger()
        val gate = object : com.example.chatbar.data.operation.AppDataOperationGate {
            override suspend fun <T> withNormalOperation(operation: suspend () -> T): T {
                val owner = currentCoroutineContext()[Job]!!
                if (stages.incrementAndGet() == 1) {
                    operation()
                    previous.complete(owner)
                    awaitCancellation()
                }
                resumed.complete(owner)
                if (mode == "cancel") awaitCancellation()
                return operation()
            }
        }
        val requests = java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests.add(chain.request())
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200).message("synthetic").header("Content-Type", "audio/mpeg")
                .body(fishPreviewMp3().toResponseBody("audio/mpeg".toMediaType())).build()
        }.build()
        val records = java.util.concurrent.CopyOnWriteArrayList<DesktopUsageRecord>()
        Fixture(gate, DesktopFishAudioCredentials(accounts),
            DesktopTransportDiagnosticsOwner(usageSink = { records += it }), client).use { f ->
            f.seed()
            f.settings.updateAppSettings { it.copy(fishAudioTtsModelId = "s3-pro") }
            f.models.saveModel(ModelConfig("model", "synthetic", "https://example.invalid", "synthetic", "mock", createdAt = 1))
            f.chats.updateSession(f.session.copy(audiobookModeEnabled = false, modelId = "model"))
            f.rewrite = true
            val id = f.coordinator.generateWhole(f.session.id, f.message.id)
            val old = withTimeout(8_000) { previous.await() }
            assertEquals(VoiceGenerationPhase.AWAITING_TEXT_CONFIRMATION, f.coordinator.batches.value.single().phase)
            if (mode != "same") accounts.select(DesktopAccountService.FISH, second)
            f.coordinator.resolveTextConfirmation(id, mode != "reject")
            assertFalse(resumed.isCompleted)
            assertTrue(requests.isEmpty())
            if (mode != "shutdown") {
                old.cancelAndJoin()
                val next = withTimeout(8_000) { resumed.await() }
                if (mode == "cancel") {
                    withTimeout(8_000) { f.coordinator.cancelAndJoinForMessage(f.session.id, f.message.id) }
                } else f.done(id)
                withTimeout(8_000) { next.join() }
                assertTrue(next.isCompleted)
            }
            withTimeout(8_000) { f.coordinator.closeAndDrain() }
            assertTrue(old.isCompleted)
            val expected = if (mode == "accept" || mode == "same") 1 else 0
            assertEquals(expected, requests.size)
            assertEquals(expected, f.voices.listForSession(f.session.id).size)
            if (expected == 1) {
                assertTrue(requests.single().header("Authorization") == "Bearer synthetic-original")
                assertEquals("s3-pro", requests.single().header("model"))
                assertEquals(first, records.last().accountId)
                assertEquals(DesktopUsageOutcome.COMPLETED, records.last().outcome)
            } else assertTrue(records.isEmpty())
            println("JOINT_HANDOFF mode=$mode stages=${stages.get()} requests=${requests.size} drained=true")
        }
    }

    @Test fun jointSwitchedAccount() = runBlocking { jointHandoff("accept") }
    @Test fun jointSameAccount() = runBlocking { jointHandoff("same") }
    @Test fun jointRejectAfterSwitch() = runBlocking { jointHandoff("reject") }
    @Test fun jointCancelAfterSwitch() = runBlocking { jointHandoff("cancel") }
    @Test fun jointShutdownDuringHandoff() = runBlocking { jointHandoff("shutdown") }


    private suspend fun pendingAccount(mode: String) {
        val accounts = DesktopAccountStore(InMemoryDesktopSecretStore())
        val accountA = accounts.saveAccount(DesktopAccountService.FISH, null, "Synthetic A", "Fish", "", "synthetic-pending-a")
        val accountB = accounts.saveAccount(DesktopAccountService.FISH, null, "Synthetic B", "Fish", "", "synthetic-pending-b")
        accounts.select(DesktopAccountService.FISH, accountA)
        val records = java.util.concurrent.CopyOnWriteArrayList<DesktopUsageRecord>()
        val diagnostics = DesktopTransportDiagnosticsOwner(usageSink = { records += it })
        Fixture(credentialsOverride = DesktopFishAudioCredentials(accounts), diagnostics = diagnostics).use { f ->
            f.seed()
            f.settings.updateAppSettings { it.copy(fishAudioTtsModelId = "s3-pro") }
            f.models.saveModel(ModelConfig("model", "synthetic", "https://example.invalid", "synthetic", "mock", createdAt = 1))
            f.chats.updateSession(f.session.copy(audiobookModeEnabled = false, modelId = "model"))
            f.rewrite = true
            val batch = f.coordinator.generateWhole(f.session.id, f.message.id)
            withTimeout(8_000) { while (f.coordinator.batches.value.none { it.id == batch && it.phase == VoiceGenerationPhase.AWAITING_TEXT_CONFIRMATION }) delay(10) }
            assertEquals(0, f.server.requestCount)
            if (mode != "unchanged") accounts.select(DesktopAccountService.FISH, accountB)
            if (mode != "reject") f.server.enqueue(f.audio())
            f.coordinator.resolveTextConfirmation(batch, mode != "reject"); f.done(batch)
            if (mode == "reject") {
                println("FISH_PENDING_ACCOUNT|reject|requests=${f.server.requestCount}|rows=${records.size}")
                assertEquals(0, f.server.requestCount); assertTrue(records.isEmpty())
            } else {
                val wire = assertNotNull(f.server.takeRequest(1, TimeUnit.SECONDS))
                val final = records.last()
                val usedA = wire.getHeader("Authorization") == "Bearer synthetic-pending-a"
                println("FISH_PENDING_ACCOUNT|$mode|requests=${f.server.requestCount}|model=${wire.getHeader("model")}|usesOriginalAccount=$usedA|attributionOriginal=${final.accountId == accountA}")
                assertEquals(1, f.server.requestCount); assertEquals("s3-pro", wire.getHeader("model"))
                assertTrue(usedA); assertEquals(accountA, final.accountId)
                assertEquals(DesktopUsageOutcome.COMPLETED, final.outcome)
            }
        }
    }
    @Test fun `pending paid text confirmation retains initial account after default switch`() = runBlocking { pendingAccount("switched") }
    @Test fun `pending paid text confirmation keeps unchanged account as normal control`() = runBlocking { pendingAccount("unchanged") }
    @Test fun `rejecting pending paid text after account switch sends no request`() = runBlocking { pendingAccount("reject") }

    @Test fun `tag rewrite waits for explicit confirmation and rejection sends no TTS`() = runBlocking {
        Fixture().use { f ->
            f.seed()
            f.models.saveModel(ModelConfig("model", "synthetic", "https://example.invalid", "synthetic", "mock", createdAt = 1))
            f.chats.updateSession(f.session.copy(audiobookModeEnabled = false, modelId = "model"))
            f.rewrite = true
            val id = f.coordinator.generateWhole(f.session.id, f.message.id)
            withTimeout(5000) { while (f.coordinator.batches.value.none { it.phase == VoiceGenerationPhase.AWAITING_TEXT_CONFIRMATION }) delay(10) }
            assertEquals(0, f.server.requestCount)
            f.coordinator.resolveTextConfirmation(id, false); f.done(id)
            assertEquals(0, f.server.requestCount); assertTrue(f.voices.listForSession(f.session.id).isEmpty())
            val next = f.coordinator.generateWhole(f.session.id, f.message.id)
            withTimeout(5000) { while (f.coordinator.batches.value.none { it.id == next && it.phase == VoiceGenerationPhase.AWAITING_TEXT_CONFIRMATION }) delay(10) }
            f.server.enqueue(f.audio()); f.coordinator.resolveTextConfirmation(next, true); f.done(next)
            assertTrue(f.voices.listForSession(f.session.id).single().taggedText.startsWith("changed"))
        }
    }

    @Test fun `cancelling confirmed text before its resumed body starts retires autoplay and later audio is not blocked`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val gate = object : com.example.chatbar.data.operation.AppDataOperationGate {
            override suspend fun <T> withNormalOperation(operation: suspend () -> T): T {
                if (calls.incrementAndGet() == 2) { entered.complete(Unit); awaitCancellation() }
                return operation()
            }
        }
        Fixture(gate).use { f ->
            f.seed()
            f.models.saveModel(ModelConfig("model", "synthetic", "https://example.invalid", "synthetic", "mock", createdAt = 1))
            f.chats.updateSession(f.session.copy(audiobookModeEnabled = false, modelId = "model"))
            f.rewrite = true
            f.coordinator.setForegroundSession(f.session.id)
            val pending = f.coordinator.generateWhole(f.session.id, f.message.id)
            withTimeout(5_000) { while (f.coordinator.batches.value.none {
                it.id == pending && it.phase == VoiceGenerationPhase.AWAITING_TEXT_CONFIRMATION }) delay(10) }
            f.coordinator.resolveTextConfirmation(pending, true)
            withTimeout(5_000) { entered.await() }
            f.coordinator.cancelAndJoinForMessage(f.session.id, f.message.id)
            assertEquals(0, f.server.requestCount)
            assertTrue(f.voices.listForSession(f.session.id).isEmpty())
            f.chats.updateSession(f.session.copy(audiobookModeEnabled = true))
            val later = f.chats.addMessage(f.message.copy(id = "later", createdAt = 3, updatedAt = 3))
            f.server.enqueue(f.audio())
            f.done(f.coordinator.generateWhole(f.session.id, later.id))
            withTimeout(5_000) { f.playback.state.first { it.playing } }
            assertEquals(1, f.output.plays); assertEquals(1, f.server.requestCount)
            val saved = f.voices.listForSession(f.session.id).single()
            assertEquals(later.id, saved.messageId)
            assertTrue(Files.exists(java.nio.file.Path.of(saved.audioPath)))
        }
    }

    @Test fun `old confirmation stage cancellation cannot retire its confirmed successor and shutdown drains both stages`() = runBlocking {
        for (closing in listOf(false, true)) {
            val previous = CompletableDeferred<Job>()
            val calls = AtomicInteger()
            val gate = object : com.example.chatbar.data.operation.AppDataOperationGate {
                override suspend fun <T> withNormalOperation(operation: suspend () -> T): T {
                    val owner = currentCoroutineContext()[Job]!!
                    if (calls.incrementAndGet() == 1) {
                        operation()
                        previous.complete(owner)
                        awaitCancellation()
                    }
                    return operation()
                }
            }
            Fixture(gate).use { f ->
                f.seed()
                f.models.saveModel(ModelConfig("model", "synthetic", "https://example.invalid", "synthetic", "mock", createdAt = 1))
                f.chats.updateSession(f.session.copy(audiobookModeEnabled = false, modelId = "model"))
                f.rewrite = true
                f.coordinator.setForegroundSession(f.session.id)
                val id = f.coordinator.generateWhole(f.session.id, f.message.id)
                val old = withTimeout(5_000) { previous.await() }
                assertEquals(VoiceGenerationPhase.AWAITING_TEXT_CONFIRMATION, f.coordinator.batches.value.single().phase)
                f.coordinator.resolveTextConfirmation(id, true)
                assertEquals(0, f.server.requestCount)
                if (closing) {
                    withTimeout(5_000) { f.coordinator.closeAndDrain() }
                    assertTrue(old.isCompleted)
                    assertEquals(0, f.server.requestCount)
                    assertTrue(f.voices.listForSession(f.session.id).isEmpty())
                } else {
                    f.server.enqueue(f.audio())
                    old.cancel()
                    f.done(id)
                    withTimeout(5_000) { f.playback.state.first { it.playing } }
                    assertEquals(1, f.server.requestCount); assertEquals(1, f.output.plays)
                    assertTrue(f.coordinator.batches.value.none { it.id == id })
                    assertTrue(Files.exists(java.nio.file.Path.of(f.voices.listForSession(f.session.id).single().audioPath)))
                    assertEquals(1, f.textCalls)
                }
            }
        }
    }

    @Test fun `global five permit batch preserves order and foreground eligibility`() = runBlocking {
        Fixture().use { f ->
            f.seed((1..8).joinToString("\n") { "<n=\"Alice\"/>[part $it]()" })
            val active = AtomicInteger(); val peak = AtomicInteger()
            f.server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val now = active.incrementAndGet(); peak.updateAndGet { maxOf(it, now) }
                    try { Thread.sleep(100); return f.audio() } finally { active.decrementAndGet() }
                }
            }
            f.coordinator.setForegroundSession(f.session.id)
            val id = f.coordinator.generateWhole(f.session.id, f.message.id)
            f.coordinator.setForegroundSession(null)
            f.done(id)
            assertEquals(8, f.voices.listForSession(f.session.id).size)
            assertTrue(peak.get() in 2..5); assertEquals(8, f.server.requestCount); assertEquals(0, f.output.plays)
            val ordered = f.voices.placementsForMessage(f.message).map { it.voice }
            assertEquals(ordered.sortedBy { it.sourceOrder }.map { it.id }, ordered.map { it.id })
        }
    }

    @Test fun `explicit translation preserves source snapshot and audiobook skips only tagging`() = runBlocking {
        Fixture().use { f ->
            f.seed()
            f.models.saveModel(ModelConfig("model", "synthetic", "https://example.invalid", "synthetic", "mock", createdAt = 1))
            f.chats.updateSession(f.session.copy(audiobookModeEnabled = true, modelId = "model", voiceLanguage = "English"))
            f.textReply = { task, messages ->
                assertEquals(FishVoiceTextTask.TRANSLATE, task)
                val inputs = Json.parseToJsonElement(messages.last().content.jsonPrimitive.content.lineSequence().filter { it.isNotBlank() }.last()).jsonArray
                buildJsonObject { put("segments", buildJsonArray { inputs.forEach { input -> add(buildJsonObject {
                    put("id", input.jsonObject["id"]!!); put("translatedText", "translated hello")
                }) } }) }.toString()
            }
            f.server.enqueue(f.audio()); f.done(f.coordinator.generateWhole(f.session.id, f.message.id))
            val v = f.voices.listForSession(f.session.id).single()
            assertEquals("hello", v.sourceText); assertEquals("translated hello", v.synthesisText)
            assertTrue(f.server.takeRequest().body.readUtf8().contains("translated hello")); assertEquals(1, f.textCalls)
        }
    }

    @Test fun `multi character whole audiobook requires an explicitly selected current binding`() = runBlocking {
        Fixture().use { f ->
            f.seed("Synthetic whole narration")
            val card = f.characters.getById("card")!!
            f.characters.save(card.copy(characters = card.characters + CharacterInfo("bob", "Bob",
                fishAudioVoice = FishAudioVoiceBinding("bob-reference", "Bob snapshot"))))
            f.settings.updateAppSettings { it.copy(assistantSegmentedBubblesEnabled = false) }
            f.done(f.coordinator.generateWhole(f.session.id, f.message.id))
            assertEquals(0, f.server.requestCount)
            f.server.enqueue(f.audio()); f.done(f.coordinator.generateWhole(f.session.id, f.message.id, "bob"))
            val voice = f.voices.listForSession(f.session.id).single()
            assertEquals("bob-reference", voice.voice.referenceId)
            assertEquals(VoiceGenerationPolicy.WHOLE_MESSAGE_SOURCE_KIND, voice.sourceSegmentKind)
            assertNull(voice.anchorId); assertEquals(0, f.textCalls)
        }
    }

}
