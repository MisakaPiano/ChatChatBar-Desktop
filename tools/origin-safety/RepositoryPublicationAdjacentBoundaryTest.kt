package com.example.chatbar.data.repository

import android.content.ContextWrapper
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.*
import com.example.chatbar.domain.card.WorldBookMigration
import java.io.File
import kotlinx.coroutines.*
import kotlinx.serialization.KSerializer
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.encoding.Decoder
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RepositoryPublicationAdjacentBoundaryTest {
    @get:Rule val temp = TemporaryFolder()
    private inner class Fixture {
        val root = temp.newFolder()
        val context = object : ContextWrapper(null) { override fun getFilesDir() = root }
        val storage = JsonFileStorage(context)
        val books = WorldBookRepository(storage)
        val cards = CharacterRepository(storage)
        val book = WorldBook(id = "w", name = "Before", createdAt = 1, updatedAt = 1)
        val card = CharacterCard(id = "c", name = "Card", greeting = "Synthetic greeting", createdAt = 1, updatedAt = 1)
        fun file(type: String, id: String) = File(root, "entities/$type/$id.json")
        suspend fun seed(embedded: Boolean = false) {
            storage.saveEntity("world_books", "w", book, WorldBook.serializer())
            storage.saveEntity("world_books", "o", book.copy(id = "o", name = "Other"), WorldBook.serializer())
            storage.saveEntity("character_cards", "c", if (embedded) card.copy(characterBook = book) else card, CharacterCard.serializer())
            storage.saveEntity("character_cards", "d", card.copy(id = "d", name = "Other"), CharacterCard.serializer())
            cards.getAll(); books.getAll()
        }
        suspend fun migrate() = WorldBookMigration(storage, cards, books).run()
    }

    @Test fun migrationReadFailureDoesNotEraseTheLastGoodCardProjection(): Unit = runBlocking {
        val f = Fixture(); f.seed()
        val originalOther = f.file("character_cards", "d").readBytes()
        val broken = "{ unreadable card source }".toByteArray()
        f.file("character_cards", "c").writeBytes(broken)
        assertTrue(runCatching { f.migrate() }.isFailure)
        assertArrayEquals(broken, f.file("character_cards", "c").readBytes())
        assertArrayEquals(originalOther, f.file("character_cards", "d").readBytes())
        assertEquals("A refused migration must retain the last good card projection", setOf("c", "d"), f.cards.getAll().map { it.id }.toSet())
    }

    @Test fun migrationBookReadFailureDoesNotEraseTheLastGoodBookProjection(): Unit = runBlocking {
        val f = Fixture(); f.seed(embedded = true)
        val originalCard = f.file("character_cards", "c").readBytes()
        val broken = "{ unreadable book target }".toByteArray()
        f.file("world_books", "w").writeBytes(broken)
        assertTrue(runCatching { f.migrate() }.isFailure)
        assertArrayEquals(broken, f.file("world_books", "w").readBytes())
        assertArrayEquals(originalCard, f.file("character_cards", "c").readBytes())
        assertEquals("A refused migration must retain the last good book projection", setOf("w", "o"), f.books.getAll().map { it.id }.toSet())
    }

    @Test fun cancellationAfterStagingBeforeReplacementMustNotPublish(): Unit = runBlocking {
        val f = Fixture(); f.seed(); val original = f.file("world_books", "w").readBytes()
        var encoded = false
        lateinit var publishing: Job
        val delegate = WorldBook.serializer()
        val cancelling = object : KSerializer<WorldBook> {
            override val descriptor = delegate.descriptor
            override fun serialize(encoder: Encoder, value: WorldBook) {
                delegate.serialize(encoder, value)
                encoded = true
                publishing.cancel(CancellationException("cancel after actual staging encoding"))
            }
            override fun deserialize(decoder: Decoder) = delegate.deserialize(decoder)
        }
        publishing = launch(start = CoroutineStart.LAZY) {
            f.storage.saveEntity("world_books", "w", f.book.copy(name = "After"), cancelling)
        }
        publishing.start(); publishing.join()
        assertTrue("Actual staging serializer must have run", encoded)
        assertTrue("Cancel the actual replacement job", publishing.isCancelled)
        assertArrayEquals("Cancellation before filesystem publication must keep the original", original, f.file("world_books", "w").readBytes())
    }

    @Test fun ordinaryReplacementAndMigrationStillCompleteWithoutCancellation(): Unit = runBlocking {
        val f = Fixture(); f.seed(embedded = true)
        f.books.replace(f.book.copy(name = "After"))
        assertEquals("After", f.books.getAll().first { it.id == "w" }.name)
        f.migrate()
        val saved = f.cards.getById("c", requireReadable = true)!!
        assertNull(saved.characterBook)
        assertTrue(saved.worldBookIds.isNotEmpty())
        assertEquals(setOf("c", "d"), f.cards.getAll().map { it.id }.toSet())
        assertTrue(f.books.getAll().any { it.name == "After" })
    }
}
