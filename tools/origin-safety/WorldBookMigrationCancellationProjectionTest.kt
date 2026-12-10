package com.example.chatbar.domain.card

import android.content.ContextWrapper
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.WorldBook
import com.example.chatbar.data.repository.CharacterRepository
import com.example.chatbar.data.repository.WorldBookRepository
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorldBookMigrationCancellationProjectionTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun cancellationAtActualBookPublicationKeepsOriginalCardAndColdRetryPayload(): Unit = runBlocking {
        val root = temp.newFolder()
        val context = object : ContextWrapper(null) { override fun getFilesDir() = root }
        val storage = JsonFileStorage(context)
        val cards = CharacterRepository(storage); val books = WorldBookRepository(storage)
        val card = File(root, "entities/character_cards/card.json").apply {
            parentFile!!.mkdirs()
            writeText("""{"id":"card","name":"Card","createdAt":1,"updatedAt":1,"futureRoot":{"raw":2e+05},
              "characterBook":{"id":"book","name":"Book","createdAt":1,"updatedAt":1,
              "futureBook":{"raw":"\u0041"},"entries":[{"id":"entry","content":"content","futureEntry":{"keep":true}}]}}""")
        }
        val original = card.readBytes()
        val bookFile = File(root, "entities/world_books/book.json")
        val interrupted = AtomicBoolean(false)
        var cardAtBoundary: ByteArray? = null
        var bookAtBoundary: ByteArray? = null
        var failure: Throwable? = null
        // Lazy start supplies the exact job before the live storage cache signal
        // can fire. Unconfined observation runs at the real publication signal;
        // no delay, fake writer, production hook or mocked output is involved.
        val migration = launch(start = CoroutineStart.LAZY) {
            try { WorldBookMigration(storage, cards, books).run() }
            catch (error: Throwable) { failure = error; throw error }
        }
        val observer = launch(Dispatchers.Unconfined) {
            storage.observeAll("world_books", WorldBook.serializer()).collect { current ->
                if (current.any { it.id == "book" } && interrupted.compareAndSet(false, true)) {
                    cardAtBoundary = card.readBytes()
                    bookAtBoundary = bookFile.readBytes()
                    migration.cancel(CancellationException("synthetic at actual book publication"))
                }
            }
        }
        try {
            migration.start(); withTimeout(15_000) { migration.join() }
        } finally { observer.cancelAndJoin() }
        assertTrue("The real publication boundary must have been reached", interrupted.get())
        assertArrayEquals("The driver must cancel before any card clear", original, cardAtBoundary)
        assertTrue(failure is CancellationException)
        assertArrayEquals(original, card.readBytes())
        assertArrayEquals(bookAtBoundary, bookFile.readBytes())
        assertFalse(File(root, "entities/world_book_migration_state.json").exists())
        assertEquals(listOf("book"), books.getAll().map { it.id })
        assertNotNull(cards.getAll().single().characterBook)
        val raw = storage.json.parseToJsonElement(bookFile.readText()).jsonObject
        assertNotNull("Published book must retain the inline unowned payload even when cancelled", raw["futureBook"])
        assertNotNull(raw.getValue("entries").jsonArray.single().jsonObject["futureEntry"])
        assertTrue(File(root, ".entity-representation-staging").listFiles().orEmpty().isEmpty())
        val cold = JsonFileStorage(context); val coldCards = CharacterRepository(cold); val coldBooks = WorldBookRepository(cold)
        WorldBookMigration(cold, coldCards, coldBooks).run()
        assertNull(coldCards.getById("card", requireReadable = true)!!.characterBook)
        assertEquals(listOf("book"), coldCards.getById("card", requireReadable = true)!!.worldBookIds)
        assertEquals(1, coldBooks.getAll().size)
        assertArrayEquals(bookAtBoundary, bookFile.readBytes())
        assertTrue(card.readText().contains("\"raw\":2e+05"))
    }
}
