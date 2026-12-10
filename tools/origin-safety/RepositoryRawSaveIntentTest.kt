package com.example.chatbar.data.repository

import android.content.ContextWrapper
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.*
import com.example.chatbar.domain.card.WorldBookPackage
import com.example.chatbar.domain.card.WorldBookTransferService
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RepositoryRawSaveIntentTest {
    @get:Rule val temp = TemporaryFolder()
    private inner class Fixture {
        val root = temp.newFolder()
        val storage = JsonFileStorage(object : ContextWrapper(null) { override fun getFilesDir() = root })
        val cards = CharacterRepository(storage)
        val books = WorldBookRepository(storage)
        fun record(type: String, id: String) = File(root, "entities/$type/$id.json").apply { parentFile.mkdirs() }
        fun objectAt(type: String, id: String) = storage.json.parseToJsonElement(record(type, id).readText()).jsonObject
    }

    @Test fun ordinaryCardEditPreservesUnknownFieldsAndResetsAliasDefault(): Unit = runBlocking {
        val f = Fixture()
        val source = f.record("character_cards", "card").apply { writeText("""{
          "id":"card","name":"Card","createdAt":1,"updatedAt":1,
          "futureRoot":{"number":2e+05,"escaped":"\u0041"},
          "characters":[{"id":"opaque:person","name":"Person","desktopEnabled":false,
            "unifiedInfo":"old setting","futurePerson":{"keep":"person"}}]}
        """) }
        val loaded = f.cards.getById("card", requireReadable = true)!!
        assertFalse(loaded.characters.single().enabled)
        f.cards.save(loaded.copy(name = "Edited", characters = loaded.characters.map { it.copy(enabled = true, unifiedInfo = "") }))
        val actual = f.cards.getById("card", requireReadable = true)!!
        assertEquals("Edited", actual.name); assertTrue(actual.characters.single().enabled)
        assertEquals("", actual.characters.single().unifiedInfo)
        val raw = f.objectAt("character_cards", "card")
        assertNotNull(raw["futureRoot"])
        assertEquals("person", raw.getValue("characters").jsonArray.single().jsonObject.getValue("futurePerson").jsonObject.getValue("keep").jsonPrimitive.content)
        assertTrue(source.readText().contains("\"number\":2e+05"))
        assertTrue(source.readText().contains("\"escaped\":\"\\u0041\""))
    }

    @Test fun ordinaryBookEditReordersKeepsAndDeletesTheRightUnownedData(): Unit = runBlocking {
        val f = Fixture()
        f.record("world_books", "book").writeText("""{
          "id":"book","name":"Book","futureBook":{"number":1e+05},"entries":[
          {"id":"a","content":"A","futureEntry":{"owner":"A"}},
          {"id":"b","content":"B","futureEntry":{"owner":"B"}}]}
        """)
        val loaded = f.books.getById("book", requireReadable = true)!!
        f.books.save(loaded.copy(entries = listOf(loaded.entries[1].copy(content = "B edited"), WorldBookEntry("new", content = "new"))))
        val actual = f.books.getById("book", requireReadable = true)!!
        assertEquals(listOf("b", "new"), actual.entries.map { it.id })
        assertEquals("B edited", actual.entries[0].content)
        val raw = f.objectAt("world_books", "book")
        assertNotNull(raw["futureBook"])
        val entries = raw.getValue("entries").jsonArray
        assertEquals("B", entries[0].jsonObject.getValue("futureEntry").jsonObject.getValue("owner").jsonPrimitive.content)
        assertNull(entries[1].jsonObject["futureEntry"])
    }

    @Test fun actualExplicitOverwriteDoesNotInheritThePreviousBookExtensions(): Unit = runBlocking {
        val f = Fixture()
        f.record("world_books", "book").writeText("""{"id":"book","name":"Existing name","createdAt":4,
          "futurePreviousOnly":{"mustNotLeak":true},"entries":[{"id":"old","content":"old","futureEntry":{"old":true}}]}""")
        val transfer = WorldBookTransferService(f.books, f.storage.json)
        val incoming = WorldBook("incoming", "Incoming name", entries = listOf(WorldBookEntry("incoming-entry", content = "replacement")))
        transfer.overwrite("book", WorldBookPackage(book = incoming))
        val actual = f.books.getById("book", requireReadable = true)!!
        assertEquals("book", actual.id); assertEquals("Existing name", actual.name)
        assertEquals(4L, actual.createdAt)
        assertEquals("replacement", actual.entries.single().content)
        val raw = f.objectAt("world_books", "book")
        assertNull(raw["futurePreviousOnly"])
        assertNull(raw.getValue("entries").jsonArray.single().jsonObject["futureEntry"])
    }

    @Test fun unreadableOrdinarySaveRefusesAndOverwriteDoesNotInventAReadableTarget(): Unit = runBlocking {
        val f = Fixture()
        val known = WorldBook("book", "Known book", entries = listOf(WorldBookEntry("entry", content = "known")), createdAt = 1)
        f.books.save(known)
        val file = f.record("world_books", "book")
        val broken = "{ broken synthetic book; unique original bytes }".toByteArray()
        file.writeBytes(broken)
        val failed = runCatching { f.books.save(known.copy(name = "ordinary edit")) }.exceptionOrNull()
        assertTrue("An ordinary edit cannot discard unreadable original data", failed is IOException)
        assertArrayEquals(broken, file.readBytes())
        val transfer = WorldBookTransferService(f.books, f.storage.json)
        // This entry point reloads the target from disk, rather than trusting a
        // cached title/identity. It must not invent a target after an unreadable
        // record. Readable import-overwrite is covered by its separate test.
        assertTrue(runCatching { transfer.overwrite("book", WorldBookPackage(book = known)) }.isFailure)
        assertArrayEquals(broken, file.readBytes())
        // The existing explicit storage replacement primitive remains usable by
        // a caller which already supplies the complete replacement identity.
        // This is an internal API control, not a UI recovery claim.
        f.storage.saveEntity("world_books", "book",
            known.copy(entries = listOf(WorldBookEntry("recovered", content = "explicit replacement"))), WorldBook.serializer())
        assertEquals("explicit replacement", f.books.getById("book", requireReadable = true)!!.entries.single().content)
    }

    @Test fun ambiguousUnownedItemEditLeavesOriginalAndNoStagingFiles(): Unit = runBlocking {
        val f = Fixture()
        val file = f.record("world_books", "book").apply { writeText("""{"id":"book","name":"Book","entries":[
          {"id":"duplicate","content":"one","future":{"owner":"one"}},
          {"id":"duplicate","content":"two","future":{"owner":"two"}}]}""") }
        val loaded = f.books.getById("book", requireReadable = true)!!
        // A title-only edit is safe even with opaque duplicate IDs; do not impose
        // a new global UUID/uniqueness rule on old readable records.
        f.books.save(loaded.copy(name = "Renamed safely"))
        val before = file.readBytes()
        val edited = f.books.getById("book", requireReadable = true)!!.let { it.copy(entries = listOf(it.entries[0].copy(content = "ambiguous"), it.entries[1])) }
        assertTrue(runCatching { f.books.save(edited) }.exceptionOrNull() is IOException)
        assertArrayEquals(before, file.readBytes())
        assertTrue(file.parentFile.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
        assertEquals("Renamed safely", f.books.getById("book", requireReadable = true)!!.name)
    }
}
