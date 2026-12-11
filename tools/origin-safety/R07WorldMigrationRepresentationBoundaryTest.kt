package com.example.chatbar.domain.card

import android.content.ContextWrapper
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.CharacterCard
import com.example.chatbar.data.repository.CharacterRepository
import com.example.chatbar.data.repository.WorldBookRepository
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class R07WorldMigrationRepresentationBoundaryTest {
    @get:Rule val temp = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private fun book(variant: String) = """{"id":"legacy","name":"Synthetic world","sourcePresetKey":"child","sourcePresetVersion":3,"createdAt":1,"updatedAt":2,"futureBook":{"variant":"$variant","value":1e+05},"entries":[{"id":"entry","content":"Same body","futureEntry":{"keep":"$variant"}}]}"""
    private fun card(embedded: String = book("inline")) = """{"id":"card","name":"Synthetic card","createdAt":1,"updatedAt":9,"futureCard":{"keep":2e+05},"worldBookIds":[],"boundWorldBookId":"legacy","characterBook":$embedded}"""
    private inner class Fixture(raw: String = card()) {
        val root = temp.newFolder()
        val context = object : ContextWrapper(null) { override fun getFilesDir(): File = root }
        val storage = JsonFileStorage(context)
        val cards = CharacterRepository(storage)
        val books = WorldBookRepository(storage)
        val cardFile = File(root, "entities/character_cards/card.json").apply { parentFile!!.mkdirs(); writeText(raw) }
        fun bookFile(id: String) = File(root, "entities/world_books/$id.json")
        suspend fun run() { WorldBookMigration(storage, cards, books).run() }
        suspend fun resultId() = cards.getById("card", true)!!.worldBookIds.single()
        suspend fun assertInlineUnknown(id: String) {
            val actual = json.parseToJsonElement(bookFile(id).readText()).jsonObject
            val expected = json.parseToJsonElement(book("inline")).jsonObject
            assertEquals(expected["futureBook"], actual["futureBook"])
            assertEquals(expected.getValue("entries").jsonArray[0].jsonObject["futureEntry"], actual.getValue("entries").jsonArray[0].jsonObject["futureEntry"])
            assertTrue(bookFile(id).readText().contains("1e+05"))
        }
    }

    @Test fun equalKnownBookWithDifferentUnknownPayloadDoesNotConsumeInlineData(): Unit = runBlocking {
        val f = Fixture()
        val existing = f.bookFile("legacy").apply { parentFile!!.mkdirs(); writeText(book("standalone")) }
        val bytes = existing.readBytes()
        f.run()
        assertArrayEquals(bytes, existing.readBytes())
        val id = f.resultId(); assertNotEquals("legacy", id)
        f.assertInlineUnknown(id)
        val first = f.bookFile(id).readBytes()
        assertNull(f.cards.getById("card", true)!!.characterBook)
        assertTrue(f.cardFile.readText().contains("2e+05"))
        f.cardFile.writeText(card())
        val coldStorage = JsonFileStorage(f.context)
        WorldBookMigration(coldStorage, CharacterRepository(coldStorage), WorldBookRepository(coldStorage)).run()
        val coldCard = CharacterRepository(JsonFileStorage(f.context)).getById("card", true)!!
        assertEquals(listOf(id), coldCard.worldBookIds)
        assertArrayEquals(first, f.bookFile(id).readBytes()); assertArrayEquals(bytes, existing.readBytes())
    }

    @Test fun equalKnownAndUnknownBookCanStillReuseUnmodifiedStandalone(): Unit = runBlocking {
        val f = Fixture()
        val existing = f.bookFile("legacy").apply { parentFile!!.mkdirs(); writeText(book("inline")) }
        val bytes = existing.readBytes()
        f.run()
        assertEquals("legacy", f.resultId())
        assertArrayEquals(bytes, existing.readBytes())
        assertEquals(1, f.books.getAll().size)
        f.assertInlineUnknown("legacy")
    }

    @Test fun incompleteInitialInputFailsBeforeAnyMigrationAndCanRetrySameRepository(): Unit = runBlocking {
        val f = Fixture(card("null"))
        val old = f.cardFile.readBytes()
        val broken = File(f.cardFile.parentFile, "broken.json").apply { writeText("{ invalid synthetic record }") }
        val brokenBytes = broken.readBytes()
        val state = File(f.root, "entities/world_book_migration_state.json")
        val stateRaw = """{"lastRunAt":1,"migratedCharacters":9,"future":"keep incomplete input"}"""
        state.writeText(stateRaw)
        val warm = f.cards.getAll()
        assertEquals(listOf("card"), warm.map { it.id })
        val error = runCatching { f.run() }.exceptionOrNull()
        assertTrue("Incomplete input must not become a successful partial migration: $error", error is IOException)
        assertArrayEquals(old, f.cardFile.readBytes()); assertArrayEquals(brokenBytes, broken.readBytes())
        assertEquals(stateRaw, state.readText()); assertEquals(warm, f.cards.getAll())
        broken.writeText("""{"id":"broken","name":"Recovered synthetic row","createdAt":1,"updatedAt":1}""")
        f.run()
        val actual = f.cards.getById("card", true)!!
        assertEquals(listOf("legacy"), actual.worldBookIds)
        assertNull(actual.boundWorldBookId)
        assertTrue(f.cardFile.readText().contains("2e+05"))
        assertEquals(setOf("card", "broken"), f.cards.getAll().map { it.id }.toSet())
        assertEquals(f.cards.getAll(), CharacterRepository(JsonFileStorage(f.context)).getAll())
    }

    @Test fun cancellationAtBookPublicationRetainsInlineSourceAndReusesPublishedBookOnRetry(): Unit = runBlocking {
        val f = Fixture(); f.cards.initialize(); f.books.initialize()
        val original = f.cardFile.readBytes()
        val state = File(f.root, "entities/world_book_migration_state.json")
        val stateRaw = """{"lastRunAt":1,"migratedCharacters":2,"future":"retain partial"}""";state.writeText(stateRaw)
        val fired = AtomicBoolean(false)
        var visible = false
        val publisher = launch(start=CoroutineStart.LAZY) { f.run() }
        val observer = launch(Dispatchers.Unconfined) {
            f.books.worldBooks.collect { rows ->
                if (rows.any { it.id == "legacy" } && fired.compareAndSet(false,true)) {
                    visible = f.books.getAll().any { it.id == "legacy" }
                    assertArrayEquals(original, f.cardFile.readBytes())
                    publisher.cancel(CancellationException("synthetic cancel after actual separate book move"))
                }
            }
        }
        try { publisher.start(); withTimeout(15_000) { publisher.join() } }
        finally { observer.cancelAndJoin() }
        assertTrue(fired.get());assertTrue(visible);assertTrue(publisher.isCancelled)
        assertArrayEquals(original, f.cardFile.readBytes());assertEquals(stateRaw,state.readText())
        f.assertInlineUnknown("legacy")
        val published=f.bookFile("legacy").readBytes()
        assertEquals(f.books.getAll(),WorldBookRepository(JsonFileStorage(f.context)).getAll())
        f.run()
        assertEquals("legacy",f.resultId());assertNull(f.cards.getById("card",true)!!.characterBook)
        assertArrayEquals(published,f.bookFile("legacy").readBytes())
        assertTrue(f.cardFile.readText().contains("2e+05"))
        assertEquals(f.cards.getAll(),CharacterRepository(JsonFileStorage(f.context)).getAll())
    }
}
