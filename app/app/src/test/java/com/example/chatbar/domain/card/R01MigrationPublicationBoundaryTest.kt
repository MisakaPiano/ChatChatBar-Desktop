package com.example.chatbar.domain.card

import android.content.ContextWrapper
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.CharacterCard
import com.example.chatbar.data.repository.CharacterRepository
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class R01MigrationPublicationBoundaryTest {
    @get:Rule val temp = TemporaryFolder()
    private inner class Fixture {
        val root = temp.newFolder()
        val context = object : ContextWrapper(null) { override fun getFilesDir(): File = root }
        val storage = JsonFileStorage(context)
        val cards = CharacterRepository(storage)
        val raw = """{"id":"c","name":"Synthetic","greeting":"Greeting","characters":[{"id":"a","name":" A ","futurePerson":7e+04},{"id":"b","name":"A"}],"futureCard":{"literal":"unchanged"},"createdAt":1,"updatedAt":9}"""
        val file = File(root, "entities/character_cards/c.json").apply { parentFile!!.mkdirs(); writeText(raw) }
        suspend fun seed(): CharacterCard = cards.getAll().single()
    }

    @Test fun actualNameMigrationPublishesBeforeItsStorageSignalCancelsTheJob(): Unit = runBlocking {
        val f = Fixture(); f.seed()
        val fired = AtomicBoolean(false)
        var visibleAtBoundary: List<String>? = null
        val publisher = launch(start = CoroutineStart.LAZY) { CharacterSpeakerMigration(f.storage, f.cards).run() }
        val observer = launch(Dispatchers.Unconfined) {
            f.storage.observeAll("character_cards", CharacterCard.serializer()).collect { rows ->
                if (rows.any { it.characters.map { p -> p.name } == listOf("A", "A (2)") } && fired.compareAndSet(false, true)) {
                    visibleAtBoundary = f.cards.cachedCharacters.single().characters.map { it.name }
                    publisher.cancel(CancellationException("synthetic cancel at real raw publication"))
                }
            }
        }
        try { publisher.start(); withTimeout(15_000) { publisher.join() } }
        finally { observer.cancelAndJoin() }
        assertTrue(fired.get()); assertTrue(publisher.isCancelled)
        assertEquals(listOf("A", "A (2)"), visibleAtBoundary)
        assertEquals(listOf("A", "A (2)"), f.cards.getAll().single().characters.map { it.name })
        val expected = f.raw.replace("\"name\":\" A \"", "\"name\":\"A\"")
            .replace("\"id\":\"b\",\"name\":\"A\"", "\"id\":\"b\",\"name\":\"A (2)\"")
        assertEquals("Only owned name bytes may change", expected, f.file.readText())
        assertEquals(f.cards.getAll(), CharacterRepository(JsonFileStorage(f.context)).getAll())
    }

    @Test fun declinedRawWritePublishesTheNewerCurrentRowBeforeFinalReconciliation(): Unit = runBlocking {
        val f = Fixture(); val expected = f.seed()
        val newer = f.raw.replace("Greeting", "Newer greeting").replace("\"updatedAt\":9", "\"updatedAt\":10")
        f.file.writeText(newer)
        val current = f.cards.getById("c", true)!!
        f.cards.withMigrationPublication {
            assertFalse(f.cards.normalizeSpeakerNamesForMigration(expected))
            assertEquals("Must be current inside the scope, before its final reload", current, f.cards.cachedCharacters.single())
            assertEquals(newer, f.file.readText())
        }
        assertEquals(current, f.cards.getAll().single()); assertEquals(newer, f.file.readText())
    }

    @Test fun declinedMissingRawWriteRemovesItsWarmRowBeforeFinalReconciliation(): Unit = runBlocking {
        val f = Fixture(); val expected = f.seed(); assertTrue(f.file.delete())
        f.cards.withMigrationPublication {
            assertFalse(f.cards.normalizeSpeakerNamesForMigration(expected))
            assertTrue(f.cards.cachedCharacters.isEmpty())
            assertFalse(f.file.exists())
        }
        assertTrue(f.cards.getAll().isEmpty()); assertFalse(f.file.exists())
    }

    @Test fun anOutsideWriterStillReconcilesWhileAMigrationScopeExists(): Unit = runBlocking {
        val f = Fixture(); f.seed()
        val normal = CharacterCard(id="normal", name="Before", greeting="Retain greeting", createdAt=1, updatedAt=1)
        f.cards.save(normal)
        val untouched = f.file.readBytes()
        val broken = File(f.file.parentFile, "broken.json").apply { writeText("{ synthetic bad row }") }
        // Context is captured before the migration scope: this is not its child writer.
        val outside = async(start = CoroutineStart.LAZY) { f.cards.save(normal.copy(name="Outside")) }
        f.cards.withMigrationPublication {
            outside.start(); outside.await()
            assertFalse("A process-global suppression flag would lose this warning", f.cards.refreshWarning.first().isNullOrBlank())
            assertEquals("Outside", f.cards.cachedCharacters.single { it.id == normal.id }.name)
            assertArrayEquals(untouched, f.file.readBytes())
        }
        assertEquals("{ synthetic bad row }", broken.readText())
        assertArrayEquals(untouched, f.file.readBytes())
        assertEquals("Retain greeting", f.cards.getById(normal.id, true)!!.greeting)
    }
}
