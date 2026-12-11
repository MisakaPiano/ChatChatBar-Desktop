package com.example.chatbar.domain.card

import android.content.ContextWrapper
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.CharacterCard
import com.example.chatbar.data.repository.CharacterRepository
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class R01MigrationPartialProgressTest {
    @get:Rule val temp = TemporaryFolder()
    private inner class Fixture {
        val root = temp.newFolder()
        val context = object : ContextWrapper(null) { override fun getFilesDir(): File = root }
        val storage = JsonFileStorage(context)
        val cards = CharacterRepository(storage)
        val firstRaw = raw("first", 30)
        val laterRaw = raw("later", 20)
        val normalRaw = """{"id":"normal","name":"Unrelated","characters":[],"future":{"keep":3e+04},"createdAt":1,"updatedAt":10}"""
        val first = file("first").apply { parentFile!!.mkdirs(); writeText(firstRaw) }
        val later = file("later").apply { writeText(laterRaw) }
        val normal = file("normal").apply { writeText(normalRaw) }
        val stateRaw = """{"lastRunAt":123,"migratedCards":4,"skippedCards":2,"futureState":"keep until success"}"""
        val state = File(root, "entities/character_speaker_migration_state.json").apply { writeText(stateRaw) }
        fun file(id: String) = File(root, "entities/character_cards/$id.json")
        fun raw(id: String, updated: Int) = """{"id":"$id","name":"Synthetic $id","characters":[{"id":"a","name":" A ","futurePerson":7e+04},{"id":"b","name":"A"}],"futureCard":{"value":2e+05,"literal":"\u0041"},"createdAt":1,"updatedAt":$updated}"""
        fun normalized(text: String) = text.replace("\"name\":\" A \"", "\"name\":\"A\"")
            .replace("\"id\":\"b\",\"name\":\"A\"", "\"id\":\"b\",\"name\":\"A (2)\"")
        suspend fun seed() {
            assertEquals(listOf("first", "later", "normal"), cards.getAll().map { it.id })
            assertEquals(listOf(" A ", "A"), cards.getAll()[1].characters.map { it.name })
        }
        fun atBoundary(): List<String> = cards.cachedCharacters.single { it.id == "first" }.characters.map { it.name }
        suspend fun assertPartialAndCold() {
            assertEquals(normalized(firstRaw), first.readText())
            assertEquals(laterRaw, later.readText())
            assertEquals(normalRaw, normal.readText())
            assertEquals(stateRaw, state.readText())
            val warm = cards.getAll()
            assertEquals(listOf("A", "A (2)"), warm.single { it.id == "first" }.characters.map { it.name })
            assertEquals(listOf(" A ", "A"), warm.single { it.id == "later" }.characters.map { it.name })
            assertEquals(warm, CharacterRepository(JsonFileStorage(context)).getAll())
        }
        suspend fun retryAndCheck() {
            val committedBytes = first.readBytes()
            CharacterSpeakerMigration(storage, cards).run()
            assertArrayEquals(committedBytes, first.readBytes())
            assertEquals(normalized(laterRaw), later.readText())
            assertEquals(normalRaw, normal.readText())
            val cold = CharacterRepository(JsonFileStorage(context)).getAll()
            assertEquals(cards.getAll(), cold)
            assertTrue(cold.filter { it.id != "normal" }.all { it.characters.map { p -> p.name } == listOf("A", "A (2)") })
            assertNotEquals(stateRaw, state.readText())
        }
    }

    @Test fun cancellationAfterFirstCommitKeepsPendingRowsAndCanRetry(): Unit = runBlocking {
        val f = Fixture(); f.seed()
        val fired = AtomicBoolean(false)
        var visible: List<String>? = null
        val publisher = launch(start = CoroutineStart.LAZY) { CharacterSpeakerMigration(f.storage, f.cards).run() }
        val observer = launch(Dispatchers.Unconfined) {
            f.storage.observeAll("character_cards", CharacterCard.serializer()).collect { rows ->
                if (rows.any { it.id == "first" && it.characters.map { p -> p.name } == listOf("A", "A (2)") } && fired.compareAndSet(false, true)) {
                    visible = f.atBoundary()
                    assertEquals(f.laterRaw, f.later.readText())
                    publisher.cancel(CancellationException("synthetic cancel with a dirty row pending"))
                }
            }
        }
        try { publisher.start(); withTimeout(15_000) { publisher.join() } }
        finally { observer.cancelAndJoin() }
        assertTrue(fired.get()); assertTrue(publisher.isCancelled)
        assertEquals(listOf("A", "A (2)"), visible)
        f.assertPartialAndCold()
        f.retryAndCheck()
    }

    @Test fun laterRealReadFailureKeepsEarlierCommitAndPendingRowsThenRetries(): Unit = runBlocking {
        val f = Fixture(); f.seed()
        val path = f.later.toPath()
        assertTrue("This host control requires real POSIX denial", path.fileSystem.supportedFileAttributeViews().contains("posix"))
        val originalPermissions = Files.getPosixFilePermissions(path)
        val denied = originalPermissions.filterNot { it in setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.GROUP_READ, PosixFilePermission.OTHERS_READ) }.toSet()
        val fired = AtomicBoolean(false)
        var visible: List<String>? = null
        val observer = launch(Dispatchers.Unconfined) {
            f.storage.observeAll("character_cards", CharacterCard.serializer()).collect { rows ->
                if (rows.any { it.id == "first" && it.characters.map { p -> p.name } == listOf("A", "A (2)") } && fired.compareAndSet(false, true)) {
                    visible = f.atBoundary()
                    Files.setPosixFilePermissions(path, denied)
                    val probe = runCatching { f.later.inputStream().use { it.read() } }
                    assertTrue("Actual filesystem refusal must occur before the migration continues", probe.exceptionOrNull() is IOException)
                }
            }
        }
        var failure: Throwable? = null
        try { failure = runCatching { CharacterSpeakerMigration(f.storage, f.cards).run() }.exceptionOrNull() }
        finally { Files.setPosixFilePermissions(path, originalPermissions); observer.cancelAndJoin() }
        assertTrue(fired.get()); assertTrue("A genuine later read failure must propagate: $failure", failure is IOException)
        assertTrue(generateSequence(failure) { it.cause }.any { it.message?.contains("later.json") == true })
        assertEquals(listOf("A", "A (2)"), visible)
        f.assertPartialAndCold()
        f.retryAndCheck()
    }
}
