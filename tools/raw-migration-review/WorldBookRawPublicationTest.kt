package com.example.chatbar.domain.card

import android.content.ContextWrapper
import android.app.Application
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.*
import com.example.chatbar.data.repository.CharacterRepository
import com.example.chatbar.data.repository.WorldBookRepository
import com.example.chatbar.domain.chat.SaveSlotRestoreJournal
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation
import java.io.FileDescriptor
import java.util.Collections
import java.util.IdentityHashMap

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], manifest = Config.NONE)
class WorldBookRawPublicationTest {
    @get:Rule val temp = TemporaryFolder()
    private inner class Fixture {
        val root = temp.newFolder()
        val context = object : ContextWrapper(null) {
            override fun getFilesDir() = root
            override fun getNoBackupFilesDir() = File(root, "no_backup").apply { mkdirs() }
        }
        val storage = JsonFileStorage(context)
        val cards = CharacterRepository(storage)
        val books = WorldBookRepository(storage)
        fun file(type: String, id: String) = File(root, "entities/$type/$id.json").apply { parentFile!!.mkdirs() }
        suspend fun migrate() = WorldBookMigration(storage, cards, books).run()
        fun objectAt(type: String, id: String) = storage.json.parseToJsonElement(file(type, id).readText()).jsonObject
    }

    @Test fun sameTypedBodyWithDifferentUnownedPayloadKeepsBothAndColdRetryStable(): Unit = runBlocking {
        val f = Fixture()
        val old = f.file("world_books", "book").apply { writeText("""{"id":"book","name":"Book","createdAt":1,"updatedAt":1,
          "entries":[{"id":"entry","content":"same body","future":{"owner":"standalone"}}]}""") }
        val oldBytes = old.readBytes()
        val card = f.file("character_cards", "card").apply { writeText("""{"id":"card","name":"Card","createdAt":1,"updatedAt":1,
          "futureCard":{"raw":2e+05},"characterBook":{"id":"book","name":"Book","createdAt":1,"updatedAt":1,
          "entries":[{"id":"entry","content":"same body","future":{"owner":"inline","raw":"\u0041"}}]}}""") }
        val original = card.readBytes()
        f.migrate()
        val actual = f.cards.getById("card", requireReadable = true)!!
        val copied = actual.worldBookIds.single()
        assertNotEquals("book", copied)
        assertArrayEquals(oldBytes, old.readBytes())
        val saved = f.file("world_books", copied).readBytes()
        val entry = f.objectAt("world_books", copied).getValue("entries").jsonArray.single().jsonObject
        assertEquals("inline", entry.getValue("future").jsonObject.getValue("owner").jsonPrimitive.content)
        assertTrue(String(saved, Charsets.UTF_8).contains("\"raw\":\"\\u0041\""))
        card.writeBytes(original)
        val cold = JsonFileStorage(f.context)
        val coldCards = CharacterRepository(cold); val coldBooks = WorldBookRepository(cold)
        WorldBookMigration(cold, coldCards, coldBooks).run()
        assertEquals(listOf(copied), coldCards.getById("card", requireReadable = true)!!.worldBookIds)
        assertEquals(2, coldBooks.getAll().size)
        assertArrayEquals(saved, f.file("world_books", copied).readBytes())
        assertArrayEquals(oldBytes, old.readBytes())
    }

    @Test fun collisionRemapsDuplicateEntryIdsWithoutLosingTheirSeparatePayload(): Unit = runBlocking {
        val f = Fixture()
        f.books.save(WorldBook("book", "Existing", createdAt = 1, updatedAt = 1))
        val card = f.file("character_cards", "card").apply { writeText("""{"id":"card","name":"Card","createdAt":1,"updatedAt":1,
          "characterBook":{"id":"book","name":"Inline","createdAt":1,"updatedAt":1,"futureBook":{"raw":1e+05},
          "entries":[{"id":"same","content":"one","future":{"owner":"one"}},
          {"id":"same","content":"two","future":{"owner":"two"}}]}}""") }
        val original = card.readBytes()
        f.migrate()
        val id = f.cards.getById("card", requireReadable = true)!!.worldBookIds.single()
        val typed = f.books.getById(id, requireReadable = true)!!
        assertEquals(2, typed.entries.map { it.id }.distinct().size)
        val entries = f.objectAt("world_books", id).getValue("entries").jsonArray
        assertEquals(listOf("one", "two"), entries.map { it.jsonObject.getValue("future").jsonObject.getValue("owner").jsonPrimitive.content })
        f.books.save(typed.copy(entries = listOf(typed.entries[1].copy(content = "edited two"), typed.entries[0])))
        val edited = f.objectAt("world_books", id).getValue("entries").jsonArray
        assertEquals(listOf("two", "one"), edited.map { it.jsonObject.getValue("future").jsonObject.getValue("owner").jsonPrimitive.content })
        assertTrue(f.file("world_books", id).readText().contains("\"raw\":1e+05"))
        assertTrue(original.isNotEmpty())
    }

    @Test fun omittedTimeDefaultsRemainReadableAndBoundOnlyEditsKeepPersonPayload(): Unit = runBlocking {
        val f = Fixture()
        f.file("character_cards", "card").writeText("""{"id":"card","name":"Card","createdAt":1,"updatedAt":1,
          "characters":[{"id":"person","name":"Person","futurePerson":{"raw":"\u0041"}}],
          "characterBook":{"id":"inline","name":"Inline","futureBook":{"raw":1e+05},
          "entries":[{"id":"entry","content":"content","futureEntry":{"keep":true}}]}}""")
        f.migrate()
        val actual = f.cards.getById("card", requireReadable = true)!!
        assertNull(actual.characterBook)
        assertNotNull(f.objectAt("character_cards", "card").getValue("characters").jsonArray.single().jsonObject["futurePerson"])
        assertNotNull(f.objectAt("world_books", actual.worldBookIds.single())["futureBook"])
        val bound = f.file("character_cards", "bound").apply { writeText("""{"id":"bound","name":"Bound","createdAt":1,"updatedAt":1,"boundWorldBookId":"inline",
          "futureRoot":{"raw":2e+05},"characters":[{"id":"p","name":"P","futurePerson":{"keep":true}}]}""") }
        val cold = JsonFileStorage(f.context);val cards = CharacterRepository(cold);val books = WorldBookRepository(cold)
        WorldBookMigration(cold, cards, books).run()
        val boundCard = cards.getById("bound", requireReadable = true)!!
        assertEquals(listOf("inline"), boundCard.worldBookIds); assertNull(boundCard.boundWorldBookId)
        assertTrue(bound.readText().contains("\"raw\":2e+05"))
        assertNotNull(f.objectAt("character_cards", "bound").getValue("characters").jsonArray.single().jsonObject["futurePerson"])
    }

    /** Host substitutes only unavailable directory fsync syscalls. All journal
     * capture, entity publication and recovery file operations remain real. */
    @Implements(android.system.Os::class)
    class DirectorySyncOnlyOs {
        companion object {
            val descriptors = Collections.synchronizedMap(IdentityHashMap<FileDescriptor, String>())
            val synced = Collections.synchronizedList(mutableListOf<String>())
            @JvmStatic @Implementation fun open(path: String, flags: Int, mode: Int): FileDescriptor {
                require(File(path).isDirectory && flags == android.system.OsConstants.O_RDONLY && mode == 0)
                return FileDescriptor().also { descriptors[it] = path }
            }
            @JvmStatic @Implementation fun fsync(fd: FileDescriptor) {
                synced += requireNotNull(descriptors[fd])
            }
            @JvmStatic @Implementation fun close(fd: FileDescriptor) {
                requireNotNull(descriptors.remove(fd))
            }
        }
    }

    @Test
    @Config(shadows = [DirectorySyncOnlyOs::class])
    fun journalRollbackRestoresOriginalBytesAndRemovesNewSeparateBook(): Unit = runBlocking {
        val f = Fixture()
        DirectorySyncOnlyOs.synced.clear(); DirectorySyncOnlyOs.descriptors.clear()
        val card = f.file("character_cards", "card").apply { writeText("""{"id":"card","name":"Card","createdAt":1,"updatedAt":1,
          "futureRoot":{"raw":2e+05},"characterBook":{"id":"inline","name":"Inline","createdAt":1,"updatedAt":1,
          "entries":[{"id":"e","content":"content","futureEntry":{"keep":true}}]}}""") }
        val original = card.readBytes()
        val error = runCatching {
            SaveSlotRestoreJournal.run(f.context, refreshAfterRecovery = { types ->
                f.storage.invalidateRecoveredEntities(types)
                f.cards.refreshAfterRepresentationWrite(); f.books.refreshAfterRepresentationWrite()
            }) {
                f.migrate()
                assertNull(f.cards.getById("card", requireReadable = true)!!.characterBook)
                assertTrue(f.file("world_books", "inline").isFile)
                throw IOException("synthetic failure after actual migration writes")
            }
        }.exceptionOrNull()
        assertTrue("Expected synthetic post-migration failure; actual: ${error?.stackTraceToString()}", error is IOException)
        assertEquals("synthetic failure after actual migration writes", error!!.message)
        assertArrayEquals(original, card.readBytes())
        assertFalse(f.file("world_books", "inline").exists())
        assertNotNull(f.cards.getById("card", requireReadable = true)!!.characterBook)
        assertTrue(File(f.root, ".entity-representation-staging").listFiles().orEmpty().isEmpty())
        assertTrue(DirectorySyncOnlyOs.synced.any { it.startsWith(f.root.canonicalPath) })
        assertTrue(DirectorySyncOnlyOs.descriptors.isEmpty())
    }
}
