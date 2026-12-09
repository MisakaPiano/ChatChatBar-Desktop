package com.example.chatbar.domain.card

import android.content.ContextWrapper
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.CharacterCard
import com.example.chatbar.data.local.entity.WorldBook
import com.example.chatbar.data.local.entity.WorldBookEntry
import com.example.chatbar.data.repository.CharacterRepository
import com.example.chatbar.data.repository.WorldBookRepository
import com.sun.nio.file.ExtendedOpenOption
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorldBookMigrationPersistenceBoundaryTest {
    @get:Rule val temp = TemporaryFolder(File(System.getProperty("ccb.boundary.tmpdir", System.getProperty("java.io.tmpdir"))).apply { mkdirs() })
    private class Fixture(val root: File, val disk: JsonFileStorage, val characters: CharacterRepository,
        val books: WorldBookRepository, val card: CharacterCard, val target: File, val cardFile: File)
    private suspend fun fixture(): Fixture {
        val root = temp.newFolder()
        val context = object : ContextWrapper(null) { override fun getFilesDir() = root }
        val disk = JsonFileStorage(context)
        val characters = CharacterRepository(disk)
        val books = WorldBookRepository(disk)
        val embedded = WorldBook("X", "embedded synthetic", entries = listOf(WorldBookEntry("entry", content = "EMBEDDED_ONLY")), createdAt = 1)
        val card = CharacterCard("card", "synthetic card", characterBook = embedded, boundWorldBookId = "X",
            worldBookIds = listOf("other"), createdAt = 1, updatedAt = 1)
        characters.save(card)
        return Fixture(root, disk, characters, books, card,
            File(root, "entities/world_books/X.json").apply { parentFile.mkdirs() }, File(root, "entities/character_cards/card.json"))
    }
    private suspend fun migrate(f: Fixture) = WorldBookMigration(f.disk, f.characters, f.books).run()
    private suspend fun currentCard(f: Fixture): CharacterCard? = CharacterRepository(JsonFileStorage(object : ContextWrapper(null) {
        override fun getFilesDir() = f.root
    })).getById(f.card.id)
    private suspend fun assertPreserved(f: Fixture, bookBytes: ByteArray, cardBytes: ByteArray, error: Throwable?) {
        val bookPreserved = bookBytes.contentEquals(f.target.readBytes())
        val cardPreserved = cardBytes.contentEquals(f.cardFile.readBytes())
        val payloadPreserved = currentCard(f)?.characterBook == f.card.characterBook
        println("PRESERVATION book=$bookPreserved card=$cardPreserved embedded=$payloadPreserved error=${error?.javaClass?.simpleName}")
        assertTrue("Unreadable existing book must not become an absent migration target", bookPreserved)
        assertTrue("Failed migration must retain original card bytes", cardPreserved)
        assertTrue("Failed migration must retain the embedded recovery payload", payloadPreserved)
        assertNotNull("A failed authoritative read must be reported", error)
        assertFalse(File(f.root, "entities/world_book_migration_state.json").exists())
    }
    private suspend fun validStandalone(f: Fixture): WorldBook = WorldBook("X", "standalone synthetic",
        entries = listOf(WorldBookEntry("standalone-entry", content = "STANDALONE_ONLY")), createdAt = 2).also { f.books.save(it) }
    private fun broken(f: Fixture): ByteArray = "{ broken synthetic WorldBook X\r\n  retained evidence\r\n".toByteArray().also(f.target::writeBytes)

    private fun corrupt(warm: Boolean) = runBlocking {
        val f = fixture()
        if (warm) { validStandalone(f); f.books.initialize() }
        val beforeBook = broken(f)
        val beforeCard = f.cardFile.readBytes()
        val error = runCatching { migrate(f) }.exceptionOrNull()
        assertPreserved(f, beforeBook, beforeCard, error)
    }
    @Test fun corruptColdBookCannotBeOverwrittenByEmbeddedMigration() = corrupt(false)
    @Test fun corruptBookAfterRepositoryInitializationStillCannotBeOverwritten() = corrupt(true)

    private fun deniedRead(warm: Boolean) = runBlocking {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val f = fixture()
        validStandalone(f)
        if (warm) f.books.initialize()
        val beforeBook = f.target.readBytes()
        val beforeCard = f.cardFile.readBytes()
        var error: Throwable? = null
        FileChannel.open(f.target.toPath(), StandardOpenOption.READ, ExtendedOpenOption.NOSHARE_READ).use {
            assertTrue("The actual filesystem fault must deny a fresh read", runCatching { f.target.readBytes() }.exceptionOrNull() is IOException)
            error = runCatching { migrate(f) }.exceptionOrNull()
        }
        assertPreserved(f, beforeBook, beforeCard, error)
    }
    @Test fun temporarilyDeniedColdBookReadCannotAuthorizeReplacement() = deniedRead(false)
    @Test fun temporarilyDeniedWarmBookReadCannotAuthorizeReplacement() = deniedRead(true)

    @Test fun corruptReadOnlyBookAndEmbeddedPayloadStayIntact() = runBlocking {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val f = fixture()
        val beforeBook = broken(f)
        val beforeCard = f.cardFile.readBytes()
        check(f.target.setReadOnly())
        assertEquals(true, Files.getAttribute(f.target.toPath(), "dos:readonly"))
        try {
            val error = runCatching { migrate(f) }.exceptionOrNull()
            assertPreserved(f, beforeBook, beforeCard, error)
        } finally { check(f.target.setWritable(true)) }
    }
    @Test fun genuinelyMissingBookIsCreatedAndCardLinksAreMigrated() = runBlocking {
        val f = fixture()
        assertFalse(f.target.exists())
        migrate(f)
        val migrated = f.books.getById("X")!!
        assertEquals(f.card.characterBook!!.entries, migrated.entries)
        val card = currentCard(f)!!
        assertNull(card.characterBook); assertNull(card.boundWorldBookId)
        assertEquals(listOf("other", "X"), card.worldBookIds)
    }
    @Test fun readableExistingBookIsPreservedByteForByte() = runBlocking {
        val f = fixture()
        val book = validStandalone(f)
        f.target.appendText("\n  \n")
        val before = f.target.readBytes()
        migrate(f)
        assertArrayEquals(before, f.target.readBytes())
        assertEquals(book.entries, f.books.getById("X")!!.entries)
        assertNull(currentCard(f)!!.characterBook)
        assertEquals(listOf("other", "X"), currentCard(f)!!.worldBookIds)
    }
    @Test fun explicitSaveCanRecoverKnownIdThenMigrationKeepsRecovery() = runBlocking {
        val f = fixture()
        broken(f)
        val recovered = WorldBook("X", "explicit synthetic recovery", entries = listOf(WorldBookEntry("recovered", content = "RECOVERED_ONLY")), createdAt = 3)
        f.books.save(recovered)
        val recoveredBytes = f.target.readBytes()
        migrate(f)
        assertArrayEquals(recoveredBytes, f.target.readBytes())
        assertEquals(recovered.entries, f.books.getById("X")!!.entries)
        assertNull(currentCard(f)!!.characterBook)
    }
}
