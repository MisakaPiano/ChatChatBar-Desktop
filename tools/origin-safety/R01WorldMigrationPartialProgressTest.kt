package com.example.chatbar.domain.card

import android.content.ContextWrapper
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.CharacterCard
import com.example.chatbar.data.local.entity.WorldBook
import com.example.chatbar.data.repository.CharacterRepository
import com.example.chatbar.data.repository.WorldBookRepository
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

class R01WorldMigrationPartialProgressTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun laterRealWriteFailureKeepsFirstWorldBindingAndRetriesPendingCard(): Unit = runBlocking {
        val root = temp.newFolder()
        val context = object : ContextWrapper(null) { override fun getFilesDir(): File = root }
        val storage = JsonFileStorage(context)
        val cards = CharacterRepository(storage)
        val books = WorldBookRepository(storage)
        val first = CharacterCard(id="first", name="First synthetic", greeting="Preserve first greeting",
            worldBookIds=listOf("book-a", "book-a", ""), boundWorldBookId="book-b", createdAt=1, updatedAt=30)
        val later = first.copy(id="later", name="Later synthetic", greeting="Preserve later greeting", updatedAt=20)
        val normal = CharacterCard(id="normal", name="Unrelated synthetic", greeting="Unrelated greeting", createdAt=1, updatedAt=10)
        cards.save(first); cards.save(later); cards.save(normal)
        books.save(WorldBook("book-a", "Unselected A", createdAt=1, updatedAt=2))
        books.save(WorldBook("book-b", "Unselected B", createdAt=1, updatedAt=2))
        assertEquals(listOf("first", "later", "normal"), cards.getAll().map { it.id })
        fun cardFile(id: String) = File(root, "entities/character_cards/$id.json")
        val firstFile = cardFile("first"); val laterFile = cardFile("later"); val normalFile = cardFile("normal")
        val pending = laterFile.readBytes(); val unrelated = normalFile.readBytes()
        val aFile = File(root, "entities/world_books/book-a.json"); val bFile = File(root, "entities/world_books/book-b.json")
        val aBytes = aFile.readBytes(); val bBytes = bFile.readBytes()
        val state = File(root, "entities/world_book_migration_state.json")
        val oldState = """{"lastRunAt":123,"migratedCharacters":7,"futureState":"retain on failure"}"""
        state.writeText(oldState)
        val directory = firstFile.parentFile.toPath()
        assertTrue(directory.fileSystem.supportedFileAttributeViews().contains("posix"))
        val permissions = Files.getPosixFilePermissions(directory)
        val denied = permissions.filterNot { it in setOf(PosixFilePermission.OWNER_WRITE, PosixFilePermission.GROUP_WRITE, PosixFilePermission.OTHERS_WRITE) }.toSet()
        val fired = AtomicBoolean(false)
        var visible: CharacterCard? = null
        var committed: ByteArray? = null
        val observer = launch(Dispatchers.Unconfined) {
            storage.observeAll("character_cards", CharacterCard.serializer()).collect { rows ->
                if (rows.any { it.id == "first" && it.boundWorldBookId == null && it.worldBookIds == listOf("book-a", "book-b") } && fired.compareAndSet(false, true)) {
                    visible = cards.cachedCharacters.single { it.id == "first" }
                    committed = firstFile.readBytes()
                    assertArrayEquals(pending, laterFile.readBytes())
                    Files.setPosixFilePermissions(directory, denied)
                    val probe = runCatching { Files.createTempFile(directory, ".synthetic-denial-", ".tmp") }
                    probe.getOrNull()?.let { Files.delete(it) }
                    assertTrue("Real staging writes must be refused before continuing", probe.exceptionOrNull() is IOException)
                }
            }
        }
        var failure: Throwable? = null
        try { failure = runCatching { WorldBookMigration(storage, cards, books).run() }.exceptionOrNull() }
        finally { Files.setPosixFilePermissions(directory, permissions); observer.cancelAndJoin() }
        assertTrue(fired.get()); assertTrue("Later migration staging must propagate I/O: $failure", failure is IOException)
        assertTrue(generateSequence(failure) { it.cause }.any { it.message?.contains("later.json") == true })
        val saved = requireNotNull(visible)
        assertEquals(first.copy(worldBookIds=listOf("book-a", "book-b"), boundWorldBookId=null, updatedAt=saved.updatedAt), saved)
        assertArrayEquals(requireNotNull(committed), firstFile.readBytes())
        assertArrayEquals(pending, laterFile.readBytes()); assertArrayEquals(unrelated, normalFile.readBytes())
        assertArrayEquals(aBytes, aFile.readBytes()); assertArrayEquals(bBytes, bFile.readBytes())
        assertEquals(oldState, state.readText())
        assertEquals(saved, cards.getAll().single { it.id == "first" })
        assertEquals(later, cards.getAll().single { it.id == "later" })
        assertEquals(cards.getAll(), CharacterRepository(JsonFileStorage(context)).getAll())
        WorldBookMigration(storage, cards, books).run()
        assertArrayEquals(requireNotNull(committed), firstFile.readBytes())
        val retried = cards.getById("later", true)!!
        assertEquals(later.copy(worldBookIds=listOf("book-a", "book-b"), boundWorldBookId=null, updatedAt=retried.updatedAt), retried)
        assertArrayEquals(unrelated, normalFile.readBytes())
        assertArrayEquals(aBytes, aFile.readBytes()); assertArrayEquals(bBytes, bFile.readBytes())
        assertEquals(cards.getAll(), CharacterRepository(JsonFileStorage(context)).getAll())
        assertNotEquals(oldState, state.readText())
    }
}
