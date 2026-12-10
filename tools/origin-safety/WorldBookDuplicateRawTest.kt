package com.example.chatbar.domain.card

import android.content.ContextWrapper
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.*
import com.example.chatbar.data.repository.WorldBookRepository
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorldBookDuplicateRawTest {
    @get:Rule val temp = TemporaryFolder()
    private inner class Fixture {
        val root = temp.newFolder()
        val storage = JsonFileStorage(object : ContextWrapper(null) { override fun getFilesDir() = root })
        val books = WorldBookRepository(storage)
        val transfers = WorldBookTransferService(books, storage.json)
        fun file(id: String) = File(root, "entities/world_books/$id.json").apply { parentFile!!.mkdirs() }
    }

    @Test fun actualDuplicateRetainsRootAndEntryPayloadWithoutChangingTheSource(): Unit = runBlocking {
        val f = Fixture()
        val original = f.file("opaque:book").apply { writeText("""{
          "id":"opaque:book","name":"Synthetic world","createdAt":1,"updatedAt":1,
          "sourcePresetKey":"source","sourcePresetVersion":2,
          "futureRoot":{"raw":2e+05,"literal":{"id":"opaque:book","filePath":"opaque:unchanged"}},
          "entries":[{"id":"opaque:entry","content":"Synthetic content","futureEntry":{"escaped":"\u0041"}}]}
        """) }
        val bytes = original.readBytes()
        val copy = f.transfers.duplicate("opaque:book")
        val actual = f.storage.json.parseToJsonElement(f.file(copy.id).readText()).jsonObject
        assertArrayEquals(bytes, original.readBytes())
        assertNotEquals("opaque:book", copy.id)
        assertNotEquals("opaque:entry", copy.entries.single().id)
        assertNull(copy.sourcePresetKey); assertNull(copy.sourcePresetVersion)
        assertEquals(f.storage.json.parseToJsonElement(String(bytes)).jsonObject["futureRoot"], actual["futureRoot"])
        assertEquals("A", actual.getValue("entries").jsonArray.single().jsonObject.getValue("futureEntry").jsonObject.getValue("escaped").jsonPrimitive.content)
        val raw = f.file(copy.id).readText()
        assertTrue(raw.contains("\"raw\":2e+05"))
        assertTrue(raw.contains("\"escaped\":\"\\u0041\""))
        assertTrue(raw.contains("\"filePath\":\"opaque:unchanged\""))
    }

    @Test fun ordinaryDuplicateKeepsKnownFieldsAndIndependentIds(): Unit = runBlocking {
        val f = Fixture()
        val source = WorldBook("source", "Synthetic", entries = listOf(WorldBookEntry("entry", content = "content", enabled = false)),
            scanDepth = 4, tokenBudget = 123, sourcePresetKey = "preset", sourcePresetVersion = 3, createdAt = 1, updatedAt = 1)
        f.books.save(source)
        val bytes = f.file(source.id).readBytes()
        val copy = f.transfers.duplicate(source.id)
        val cold = WorldBookRepository(JsonFileStorage(object : ContextWrapper(null) { override fun getFilesDir() = f.root }))
        val read = cold.getById(copy.id, requireReadable = true)!!
        // Repository save owns updatedAt; its final stamp can be later than the
        // transfer's planned timestamp. All other returned fields must agree.
        assertEquals(copy.copy(updatedAt = read.updatedAt), read)
        assertNotEquals(source.id, read.id); assertNotEquals(source.entries.single().id, read.entries.single().id)
        assertEquals("content", read.entries.single().content); assertFalse(read.entries.single().enabled)
        assertEquals(4, read.scanDepth); assertEquals(123, read.tokenBudget)
        assertNull(read.sourcePresetKey); assertNull(read.sourcePresetVersion)
        assertArrayEquals(bytes, f.file(source.id).readBytes())
        assertEquals(2, cold.getAll().size)
    }
}
