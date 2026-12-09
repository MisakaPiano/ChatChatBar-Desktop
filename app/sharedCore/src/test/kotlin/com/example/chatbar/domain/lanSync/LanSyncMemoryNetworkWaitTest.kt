package com.example.chatbar.domain.lanSync

import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.*
import com.example.chatbar.data.repository.*
import com.example.chatbar.domain.chat.ContextWindowManager
import com.example.chatbar.domain.memory.*
import com.example.chatbar.domain.model.EffectiveModelResolver
import com.example.chatbar.domain.model.PresetModelCatalogSource
import java.io.Closeable
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlin.test.*

/** Real maintenance producer and signed native nodes; the network protection result is synthetic. */
class LanSyncMemoryNetworkWaitTest {
    private fun fixture(work: suspend (Fixture) -> Unit): Unit = runBlocking {
        val root = Files.createTempDirectory("synthetic-memory-wait-sync-").toRealPath()
        val f = Fixture(root)
        try { withTimeout(60_000) { work(f) } }
        finally { f.close(); check(root.toFile().deleteRecursively()) }
    }

    private class Fixture(val root: Path) {
        val group = LanSyncGroupNodeTest.Group(root)
        val source = group.End(0)
        val target = group.End(1)
        val storage = JsonFileStorage(source.data)
        val chats = ChatRepository(storage)
        val settings = SettingsRepository(storage)
        val memories = MemoryRepository(storage)
        val models = ModelRepository(storage)
        val model = ModelConfig("synthetic-model", "Synthetic", "https://invalid.example", "synthetic", "synthetic", createdAt = 1)
        val waiting = ChatSession("waiting-a", "card-a", "Synthetic waiting conversation", modelId = model.id,
            longTermMemoryEnabled = true, createdAt = 1, updatedAt = 1)
        val independent = ChatSession("independent-b", "card-b", "Synthetic independent conversation",
            longTermMemoryEnabled = false, createdAt = 2, updatedAt = 2)
        @Volatile var allowHead = false
        val aiCalls = AtomicInteger()
        val networkChecks = AtomicInteger()
        val ownedJob = SupervisorJob()
        val scope = CoroutineScope(ownedJob + Dispatchers.Default)
        var networkRestored: (() -> Unit)? = null
        @Volatile var online = false
        val networkRejected = CompletableDeferred<String>()
        val platform = object : MemoryMaintenancePlatform {
            override fun onNetworkRestored(action: () -> Unit): Closeable {
                networkRestored = action
                return Closeable { networkRestored = null }
            }
            override suspend fun <T> run(sessionId: String, requireValidatedInternet: Boolean, block: suspend () -> T): T {
                assertTrue(requireValidatedInternet)
                networkChecks.incrementAndGet()
                if (!online) {
                    networkRejected.complete(sessionId)
                    throw MemoryBackgroundProtectionException("Synthetic validated network unavailable")
                }
                return block()
            }
        }
        val ai = object : MemoryAiClient {
            private fun forbidden(): Nothing { aiCalls.incrementAndGet(); error("SYNTHETIC_NO_MODEL_CALL_EXPECTED") }
            override suspend fun episode(model: ModelConfig, renderedTurns: String, summaryPromptMaxChars: Int,
                onStreamingSummary: ((String) -> Unit)?, validate: (EpisodeResponse) -> Unit): EpisodeResponse = forbidden()
            override suspend fun compression(model: ModelConfig, kind: MemoryCompressionKind, forcedConsumedChildIds: List<String>,
                renderedChildren: String, onStreamingSummary: ((String) -> Unit)?, validate: (CompressionResponse) -> Unit): CompressionResponse = forbidden()
            override suspend fun head(model: ModelConfig, mode: MemoryHeadUpdateMode, throughT: Long, currentHead: String,
                archive: String, sourceTurns: String, validate: (HeadResponse) -> Unit): HeadResponse {
                if (!allowHead) return forbidden()
                aiCalls.incrementAndGet()
                return HeadResponse(throughT, location = "Synthetic square", goals = "Continue safely").also(validate)
            }
        }
        val service = LongTermMemoryService(chats, memories, settings, ai, ContextWindowManager())
        val owner = LongTermMemoryAutoMaintenanceCoordinator(platform, scope, chats, settings,
            EffectiveModelResolver(models, settings, object : PresetModelCatalogSource {
                override val catalog = PresetModelCatalog()
                override val modelCatalogVersion: Int? = null
            }), service)

        suspend fun enterWaitingThenSwitchAndReconnect(beforeWait: suspend () -> Unit = {}) {
            models.saveModel(model)
            settings.saveAppSettings(AppSettings(defaultModelId = model.id))
            chats.createSession(waiting); chats.createSession(independent)
            chats.addMessage(ChatMessage.create(waiting.id, MessageRole.USER, "Retained user message in waiting conversation"))
            chats.addMessage(ChatMessage.create(independent.id, MessageRole.USER, "Independent outgoing message"))
            service.ensureMigrated(waiting.id)
            beforeWait()
            owner.selectSession(waiting.id)
            owner.enqueue(waiting.id, MemoryMaintenanceTrigger.USER_MESSAGE_PERSISTED)
            assertEquals(waiting.id, withTimeout(10_000) { networkRejected.await() })
            withTimeout(10_000) {
                chats.sessions.first { rows -> rows.any { it.id == waiting.id && it.memoryArchiveStatus == MemoryUpdateStatus.WAITING_FOR_NETWORK } }
            }
            owner.selectSession(independent.id)
            online = true
            requireNotNull(networkRestored).invoke()
            withTimeout(10_000) { owner.runningSessions.first { independent.id !in it } }
            assertEquals(MemoryUpdateStatus.WAITING_FOR_NETWORK, chats.getSession(waiting.id)?.memoryArchiveStatus)
            assertEquals(1, networkChecks.get())
            assertEquals(0, aiCalls.get())
            println("MEMORY_WAIT_PRODUCER_CONFIRMED switched=true reconnected=true waiting=true modelCalls=0")
        }

        fun waitingOriginals(): Map<String, ByteArray> = Files.walk(source.data).use { paths ->
            paths.filter(Files::isRegularFile).filter { it.fileName.toString().contains(waiting.id) }.toList()
                .associate { source.data.relativize(it).toString() to Files.readAllBytes(it) }
        }
        suspend fun close() { owner.closeNetworkSubscription(); ownedJob.cancelAndJoin() }
    }

    @Test fun aNetworkWaitingProducerDoesNotBlockSignedIndependentSendAndReceive(): Unit = fixture { f ->
        val origin = f.source.enroll(); val receiver = f.target.enroll()
        f.enterWaitingThenSwitchAndReconnect()
        val before = f.waitingOriginals(); assertTrue(before.isNotEmpty())
        val waiting = requireNotNull(f.chats.getSession(f.waiting.id))
        val record = LanSyncRecord("chat_sessions", waiting.id, lanSyncJson.encodeToJsonElement(ChatSession.serializer(), waiting).jsonObject)
        assertEquals("SYNC_BUSY_MEMORY", assertFailsWith<IllegalArgumentException> { LanSyncScope.validateRecord(record) }.message,
            "Untrusted/wire record validation must stay strict")

        // The original production counter fails here before reaching the independent unit.
        val view = origin.inspect()
        val held = requireNotNull(view.plan).units.getValue("conversation/${f.waiting.id}")
        assertEquals(LanSyncGroupNativeStage.LOCAL_RESOURCE_BLOCKED, held.stage)
        assertEquals("SYNC_GROUP_LOCAL_MEMORY_WAITING", held.code)
        assertFailsWith<IllegalArgumentException> { origin.commit(view.review(setOf("conversation/${f.waiting.id}"))) }
        f.source.send(origin, origin.commit(view.review(setOf("conversation/${f.independent.id}"))))
        receiver.apply(requireNotNull(f.target.scan(receiver).plan))
        val targetChats = ChatRepository(JsonFileStorage(f.target.data))
        assertNull(targetChats.getSession(f.waiting.id))
        assertEquals("Independent outgoing message", targetChats.getMessages(f.independent.id).single().content)
        val reply = targetChats.addMessage(ChatMessage.create(f.independent.id, MessageRole.USER, "Independent signed reply"))
        f.target.send(receiver, receiver.commit(receiver.inspect().review(setOf("conversation/${f.independent.id}"))))
        origin.apply(requireNotNull(f.source.scan(origin).plan))
        val reloaded = ChatRepository(JsonFileStorage(f.source.data))
        assertEquals(reply.content, reloaded.getMessages(f.independent.id).single { it.id == reply.id }.content)
        before.forEach { (path, bytes) -> assertContentEquals(bytes, Files.readAllBytes(f.source.data.resolve(path))) }
        assertEquals(MemoryUpdateStatus.WAITING_FOR_NETWORK, f.chats.getSession(f.waiting.id)?.memoryArchiveStatus)
        assertEquals("SYNC_GROUP_LOCAL_MEMORY_WAITING", f.source.open().inspect().plan!!.units.getValue("conversation/${f.waiting.id}").code)
        assertEquals(0, f.aiCalls.get())
        // Resume through the real owner; never forge IDLE in the captured data.
        // Complete three source turns so the real HEAD owner has a legitimate successful retry.
        f.chats.addMessage(ChatMessage.create(f.waiting.id, MessageRole.ASSISTANT, "Synthetic first answer"))
        repeat(2) { index ->
            f.chats.addMessage(ChatMessage.create(f.waiting.id, MessageRole.USER, "Synthetic continued turn $index"))
            f.chats.addMessage(ChatMessage.create(f.waiting.id, MessageRole.ASSISTANT, "Synthetic answer $index"))
        }
        f.allowHead = true
        f.owner.selectSession(f.waiting.id)
        requireNotNull(f.networkRestored).invoke()
        withTimeout(25_000) {
            f.chats.sessions.first { rows -> rows.any { it.id == f.waiting.id &&
                it.memoryArchiveStatus == MemoryUpdateStatus.IDLE && it.memoryHeadStatus == MemoryUpdateStatus.IDLE } }
            f.owner.runningSessions.first { f.waiting.id !in it }
        }
        val resumed = f.source.open()
        val ready = resumed.inspect()
        assertEquals(LanSyncGroupNativeStage.LOCAL_PROPOSAL, ready.plan!!.units.getValue("conversation/${f.waiting.id}").stage)
        f.source.send(resumed, resumed.commit(ready.review(setOf("conversation/${f.waiting.id}"))))
        receiver.apply(requireNotNull(f.target.scan(receiver).plan))
        val received = ChatRepository(JsonFileStorage(f.target.data)).getMessages(f.waiting.id)
        assertEquals(6, received.size)
        assertEquals(1, received.count { it.content == "Retained user message in waiting conversation" })
        assertEquals(1, f.aiCalls.get())
    }

    @Test fun waitingEnrollmentRetainsTheUnitAndCannotBypassStrictWireOrExplicitChoices(): Unit = fixture { f ->
        f.enterWaitingThenSwitchAndReconnect()
        val before = f.waitingOriginals()
        val node = f.source.enroll()
        val unit = "conversation/${f.waiting.id}"
        val view = node.inspect()
        assertEquals(LanSyncGroupNativeStage.LOCAL_RESOURCE_BLOCKED, view.plan!!.units.getValue(unit).stage)
        assertNotNull(LanSyncGroupDisplay.missingLocalImageNotice(LanSyncLocalCapture.MEMORY_WAITING))
        val local = LanSyncGroupResolutionSource.Local
        assertFailsWith<IllegalArgumentException> { node.prepareResolution(mapOf(unit to LanSyncGroupResolutionChoice.Keep(local))) }
        assertFailsWith<IllegalArgumentException> { node.prepareResolution(mapOf(unit to LanSyncGroupResolutionChoice.Keep(local, mapOf("copy" to local)))) }
        f.source.workspace.captureGroup(f.group.identities[0].fingerprint).use { capture ->
            assertEquals("SYNC_BUSY_MEMORY", assertFailsWith<IllegalArgumentException> { LanSyncScope.validateGraph(capture.snapshot) }.message)
            assertEquals(LanSyncLocalCapture.MEMORY_WAITING, assertFailsWith<IllegalArgumentException> {
                LanSyncGroupUnitCodec(f.source.base).prepare(capture, unit).close()
            }.message)
            assertEquals("SYNC_BUSY_MEMORY", assertFailsWith<IllegalArgumentException> {
                LanSyncGroupUnitCodec(f.source.base).prepareValidated(capture.snapshot, unit, capture.snapshot.units().getValue(unit)).close()
            }.message)
            val dropped = capture.snapshot.copy(records = capture.snapshot.records.filter { it.unit != unit })
            assertEquals(LanSyncLocalCapture.MEMORY_WAITING, assertFailsWith<IllegalArgumentException> {
                LanSyncLocalCapture.requireRetained(capture.snapshot, dropped)
            }.message)
            val changed = capture.snapshot.copy(records = capture.snapshot.records.map { row -> if (row.type == "chat_sessions" && row.id == f.waiting.id)
                row.copy(body = JsonObject(row.body + ("memoryHeadStatus" to JsonPrimitive("UPDATING")))) else row })
            assertEquals("SYNC_BUSY_MEMORY", assertFailsWith<IllegalArgumentException> { LanSyncLocalCapture.validate(changed) }.message)
        }
        val later = node.prepareResolution(mapOf(unit to LanSyncGroupResolutionChoice.Later))
        assertNull(node.resolve(later.acknowledge(later.binding, later.requiredBindings, later.requiredRestorations)))
        assertTrue(f.source.open().inspect().resolutions.any { it.operation == later.operation && unit in it.heldUnits && !it.applied })
        before.forEach { (path, bytes) -> assertContentEquals(bytes, Files.readAllBytes(f.source.data.resolve(path))) }
    }

    @Test fun aPublishedWaitingUnitRetainsItsFrontierWhileAnAppliedIndependentWriteRecoversAfterColdOpen(): Unit = fixture { f ->
        val origin = f.source.enroll(); val receiver = f.target.enroll()
        val held = "conversation/${f.waiting.id}"; val independent = "conversation/${f.independent.id}"
        var previous: LanSyncGroupAppliedUnit? = null
        f.enterWaitingThenSwitchAndReconnect {
            // This test begins from an already opened B, not a post-baseline local migration.
            f.service.ensureMigrated(f.independent.id)
            f.source.send(origin, origin.commit(origin.inspect().review(setOf(held, independent))))
            receiver.apply(requireNotNull(f.target.scan(receiver).plan))
            previous = origin.inspect().nativeState.units.getValue(held)
        }
        val before = f.waitingOriginals()
        val beforeIncoming = origin.inspect()
        val independentBefore = beforeIncoming.plan!!.units.getValue(independent)
        assertEquals(LanSyncGroupNativeStage.UNCHANGED, independentBefore.stage, "Only A should change after reconnect; B=${independentBefore.code}")
        assertEquals(independentBefore.applied!!.valueHash, independentBefore.currentHash)
        val targetRepo = ChatRepository(JsonFileStorage(f.target.data))
        val message = targetRepo.addMessage(ChatMessage.create(f.independent.id, MessageRole.USER, "Independent cold-recovery message"))
        val sent = receiver.commit(receiver.inspect().review(setOf(independent)))
        f.target.send(receiver, sent)
        val incomingView = f.source.scan(origin)
        val incoming = requireNotNull(incomingView.plan)
        assertEquals(LanSyncGroupNativeStage.READY_CONTENT, incoming.units.getValue(independent).stage,
            "B=${incoming.units.getValue(independent).code}; reductions=${incomingView.incomingReview?.reductions?.keys}")
        assertEquals(setOf(independent), incoming.advances.keys)
        assertEquals(previous, origin.inspect().nativeState.units.getValue(held))
        var writes = 0
        f.source.hook = { stage -> if (stage == "NATIVE_DATA_APPLIED") {
            writes++
            if (writes == 1) error("SYNTHETIC_AFTER_NATIVE_APPLIED_BEFORE_RECEIPT")
        } }
        assertEquals("SYNTHETIC_AFTER_NATIVE_APPLIED_BEFORE_RECEIPT", assertFailsWith<IllegalStateException> {
            origin.apply(incoming)
        }.message)
        assertEquals(1, writes)
        assertTrue(f.source.workspace.applied(incoming.plan.transaction))
        assertEquals(message.content, ChatRepository(JsonFileStorage(f.source.data)).getMessages(f.independent.id).single { it.id == message.id }.content)
        val cold = f.source.open(workspaceOwner = f.source.openWorkspace())
        val recovered = cold.inspect()
        assertEquals(1, writes, "Cold recovery must not apply data a second time")
        assertEquals(previous, recovered.nativeState.units.getValue(held))
        assertEquals(setOf(sent.entry.version.reference()), recovered.nativeState.units.getValue(independent).frontiers)
        assertEquals(LanSyncLocalCapture.MEMORY_WAITING, recovered.plan!!.units.getValue(held).code)
        assertTrue(recovered.plan!!.advances.isEmpty())
        before.forEach { (name, bytes) -> assertContentEquals(bytes, Files.readAllBytes(f.source.data.resolve(name))) }
        assertEquals(0, f.aiCalls.get())
    }

    @Test fun activeMemoryAndPendingRepositoryJournalRemainHardRefusals(): Unit = fixture { f ->
        f.chats.createSession(f.waiting)
        val active = f.waiting.copy(memoryUpdateStatus = MemoryUpdateStatus.UPDATING, memoryArchiveStatus = MemoryUpdateStatus.UPDATING)
        f.chats.saveSessionSettingsDraft(f.waiting, active)
        val before = f.waitingOriginals()
        assertEquals("SYNC_BUSY_MEMORY", assertFailsWith<IllegalArgumentException> {
            f.source.workspace.captureGroup("synthetic").close()
        }.message)
        before.forEach { (path, bytes) -> assertContentEquals(bytes, Files.readAllBytes(f.source.data.resolve(path))) }
        f.chats.saveSessionSettingsDraft(requireNotNull(f.chats.getSession(active.id)), f.waiting)
        val pending = Files.createDirectories(f.source.data.resolve("entities/memory_commit_journals")).resolve("pending.json")
        Files.writeString(pending, "{}")
        assertEquals("SYNC_PENDING_REPOSITORY_WORK", assertFailsWith<IllegalArgumentException> {
            f.source.workspace.captureGroup("synthetic").close()
        }.message)
        assertEquals("{}", Files.readString(pending))
    }
}
