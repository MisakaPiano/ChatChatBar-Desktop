package com.example.chatbar.domain.lanSync

import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.FormatCard
import com.example.chatbar.data.repository.FormatCardRepository
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.util.UUID
import kotlin.test.*

class LanSyncFormatDefaultsTest {
    @Test fun deletingAnInUseFormatKeepsTheCardAndThePersistedSession(): Unit = runBlocking {
        val root = Files.createTempDirectory("synthetic-used-format-").toRealPath()
        try {
            val storage = JsonFileStorage(root)
            val formats = FormatCardRepository(storage, JsonFileStorage(root.toFile().canonicalFile.toPath()))
            val card = FormatCard("format", "Synthetic format", "Synthetic template", createdAt = 1)
            val session = com.example.chatbar.data.local.entity.ChatSession("session", "character", "Synthetic conversation",
                formatCardId = card.id, createdAt = 1, updatedAt = 1)
            formats.save(card)
            storage.saveEntity("chat_sessions", session.id, session, com.example.chatbar.data.local.entity.ChatSession.serializer())
            val original = Files.readAllBytes(root.resolve("entities/chat_sessions/session.json"))
            assertFailsWith<IllegalStateException> { formats.delete(card.id) }
            assertEquals(card, FormatCardRepository(JsonFileStorage(root)).getById(card.id))
            assertContentEquals(original, Files.readAllBytes(root.resolve("entities/chat_sessions/session.json")))
            LanSyncWorkspace(root, Files.createDirectory(root.resolve("sync")), root::resolve).captureGroup("local").close()
            val sessions = com.example.chatbar.data.repository.ChatRepository(storage)
            sessions.saveSessionSettingsDraft(session, session.copy(formatCardId = null))
            formats.delete(card.id)
            assertNull(FormatCardRepository(JsonFileStorage(root)).getById(card.id))
            assertNotNull(sessions.getSession(session.id))
        } finally { check(root.toFile().deleteRecursively()) }
    }

    @Test fun oldDanglingFormatKeepsItsConversationWhileIndependentCaptureAndEnrollmentContinue() = runBlocking {
        val root = Files.createTempDirectory("synthetic-missing-format-").toRealPath()
        try {
            val storage = JsonFileStorage(root)
            val session = com.example.chatbar.data.local.entity.ChatSession("session", "character", "Synthetic old conversation",
                formatCardId = "missing", createdAt = 1, updatedAt = 1)
            storage.saveEntity("chat_sessions", session.id, session, com.example.chatbar.data.local.entity.ChatSession.serializer())
            val independent = session.copy(id = "independent", formatCardId = null)
            storage.saveEntity("chat_sessions", independent.id, independent, com.example.chatbar.data.local.entity.ChatSession.serializer())
            val original = Files.readAllBytes(root.resolve("entities/chat_sessions/session.json"))
            val workspace = LanSyncWorkspace(root, Files.createDirectory(root.resolve("sync")), root::resolve)
            assertEquals("SYNC_MISSING_FORMAT", assertFailsWith<IllegalArgumentException> { workspace.capture("local").close() }.message)
            workspace.captureGroup("local").use { capture ->
                assertEquals(setOf("conversation/session"), capture.blockedResourceUnits)
                assertEquals("missing", capture.snapshot.records.single { it.key == "chat_sessions/session" }.text("formatCardId"))
                val codec = LanSyncGroupUnitCodec(Files.createDirectory(root.resolve("codec")), capture.snapshot.coveredTypes)
                codec.prepare(capture, "conversation/independent")
                assertFailsWith<IllegalArgumentException> { codec.prepare(capture, "conversation/session") }
                val changed = capture.snapshot.copy(records = capture.snapshot.records.map { record ->
                    if (record.key == "chat_sessions/session") record.copy(body = kotlinx.serialization.json.JsonObject(record.body +
                        ("title" to kotlinx.serialization.json.JsonPrimitive("Unapproved overwrite")))) else record
                })
                assertFailsWith<IllegalArgumentException> {
                    workspace.apply(LanSyncPlan(UUID.randomUUID().toString(), changed, emptyMap()),
                        capture.snapshot.hashes(), "local", emptyMap(), isolateLocalImages = true)
                }
                val newlyDangling = capture.snapshot.copy(records = capture.snapshot.records.map { record ->
                    if (record.key == "chat_sessions/independent") record.copy(body = kotlinx.serialization.json.JsonObject(record.body +
                        ("formatCardId" to kotlinx.serialization.json.JsonPrimitive("another-missing")))) else record
                })
                assertFailsWith<IllegalArgumentException> {
                    workspace.apply(LanSyncPlan(UUID.randomUUID().toString(), newlyDangling, emptyMap()),
                        capture.snapshot.hashes(), "local", emptyMap(), isolateLocalImages = true)
                }
            }
            assertContentEquals(original, Files.readAllBytes(root.resolve("entities/chat_sessions/session.json")))
        } finally { check(root.toFile().deleteRecursively()) }
    }

    @Test fun actualRepositoriesKeepDifferentLocalDefaultsAndAlignSharedPresetAcrossColdReopen() = runBlocking {
        val a = Files.createTempDirectory("lan-format-a-").toRealPath(); val b = Files.createTempDirectory("lan-format-b-").toRealPath()
        val repoA = FormatCardRepository(JsonFileStorage(a)); val repoB = FormatCardRepository(JsonFileStorage(b))
        val common = FormatCard("a-shared", "同源格式", "合成正文", isDefault = true,
            sourcePresetKey = "synthetic/format", sourcePresetVersion = 1, createdAt = 1)
        repoA.save(common)
        repoB.save(common.copy(id = "b-shared", isDefault = false, createdAt = 2))
        repoB.save(FormatCard("b-default", "另一默认格式", "另一合成正文", isDefault = true, createdAt = 1))
        val stateA = Files.createTempDirectory("lan-format-state-a-").toRealPath(); val stateB = Files.createTempDirectory("lan-format-state-b-").toRealPath()
        val wa = LanSyncWorkspace(a, stateA, { a.resolve(it) }); val wb = LanSyncWorkspace(b, stateB, { b.resolve(it) })
        wa.capture("computer").use { left -> wb.capture("phone").use { originalRight ->
            val projection = LanSyncPresetProjection.propose(left.snapshot.records, originalRight.snapshot.records)
            assertEquals(listOf(LanSyncIdBinding("format_cards", "b-shared", "a-shared")), projection.bindings)
            wb.capture("phone", projection).use { right ->
                val plan = LanSyncPlanner.plan(left.snapshot, right.snapshot, LanSyncBaseline("phone", ownerId = "computer"), emptyMap(), UUID.randomUUID().toString())
                wa.apply(plan, left.snapshot.hashes(), "computer", emptyMap())
                wb.apply(plan, right.snapshot.hashes(), "phone", emptyMap(), projection)
            }
            val coldA = FormatCardRepository(JsonFileStorage(a)); val coldB = FormatCardRepository(JsonFileStorage(b))
            assertEquals("a-shared", coldA.getDefault()?.id); assertEquals("b-default", coldB.getDefault()?.id)
            assertEquals(1, coldA.getAll().count { it.isDefault }); assertEquals(1, coldB.getAll().count { it.isDefault })
            assertFalse(requireNotNull(coldA.getById("b-default")).isDefault)
            assertFalse(requireNotNull(coldB.getById("b-shared")).isDefault)
            assertEquals(common.content, coldB.getById("b-shared")?.content)
            wa.capture("computer").use { afterA -> wb.capture("phone", projection).use { afterB ->
                assertEquals(afterA.snapshot.hashes(), afterB.snapshot.hashes())
            } }
        } }
    }
}
