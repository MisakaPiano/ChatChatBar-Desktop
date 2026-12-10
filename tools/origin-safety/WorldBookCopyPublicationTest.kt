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

class WorldBookCopyPublicationTest {
    @get:Rule val temp = TemporaryFolder()
    private inner class Fixture {
        val root = temp.newFolder()
        val context = object : ContextWrapper(null) { override fun getFilesDir() = root }
        val storage = JsonFileStorage(context)
        val books = WorldBookRepository(storage)
        fun file(id: String) = File(root, "entities/world_books/$id.json").apply { parentFile!!.mkdirs() }
        fun objectAt(id: String) = storage.json.parseToJsonElement(file(id).readText()).jsonObject
        suspend fun copy(id: String) = WorldBookTransferService(books, storage.json).duplicate(id)
    }

    @Test fun actualDuplicateKeepsSeparatePayloadsWithDuplicateSourceEntryIds(): Unit = runBlocking {
        val f = Fixture()
        val source = f.file("source").apply { writeText("""{"id":"source","name":"Source","createdAt":1,"updatedAt":1,
          "entries":[{"id":"duplicate","content":"one","future":{"owner":"one","raw":2e+05}},
          {"id":"duplicate","content":"two","future":{"owner":"two","raw":"\u0041"}}]}""") }
        val before = source.readBytes()
        val copy = f.copy("source")
        assertEquals(2, copy.entries.map { it.id }.distinct().size)
        val entries = f.objectAt(copy.id).getValue("entries").jsonArray
        assertEquals(listOf("one", "two"), entries.map { it.jsonObject.getValue("future").jsonObject.getValue("owner").jsonPrimitive.content })
        val raw = f.file(copy.id).readText()
        assertTrue(raw.contains("\"raw\":2e+05")); assertTrue(raw.contains("\"raw\":\"\\u0041\""))
        assertArrayEquals(before, source.readBytes())
    }

    @Test fun actualDuplicateUsesReadableCurrentFileAfterAnEarlierRepositorySnapshot(): Unit = runBlocking {
        val f = Fixture()
        f.books.save(WorldBook("source", "Before", entries = listOf(WorldBookEntry("entry", content = "before")), createdAt = 1, updatedAt = 1))
        f.books.initialize(); assertEquals("Before", f.books.getAll().single().name)
        val source = f.file("source").apply { writeText("""{"id":"source","name":"Current","createdAt":1,"updatedAt":2,
          "futureCurrent":{"keep":true},"entries":[{"id":"entry","content":"current","futureEntry":{"keep":true}}]}""") }
        val before = source.readBytes()
        val copy = f.copy("source")
        assertEquals("current", copy.entries.single().content)
        assertTrue(copy.name.startsWith("Current"))
        assertNotNull(f.objectAt(copy.id)["futureCurrent"])
        assertNotNull(f.objectAt(copy.id).getValue("entries").jsonArray.single().jsonObject["futureEntry"])
        assertArrayEquals(before, source.readBytes())
    }

    @Test fun refusedOccupiedTargetKeepsBothFilesAndNoStagingLeftovers(): Unit = runBlocking {
        val f = Fixture()
        f.file("source").writeText("""{"id":"source","name":"Source","createdAt":1,"updatedAt":1,"future":{"owner":"source"},"entries":[]}""")
        f.file("occupied").writeText("""{"id":"occupied","name":"Occupied","createdAt":2,"updatedAt":2,"future":{"owner":"occupied"},"entries":[]}""")
        val beforeSource = f.file("source").readBytes(); val beforeTarget = f.file("occupied").readBytes()
        val failure = runCatching { f.books.copyRepresentationFrom("source") { it.copy(id = "occupied", name = "Copy") } }.exceptionOrNull()
        assertNotNull(failure)
        assertArrayEquals(beforeSource, f.file("source").readBytes())
        assertArrayEquals(beforeTarget, f.file("occupied").readBytes())
        assertEquals(2, f.books.getAll().size)
        assertTrue(f.file("source").parentFile!!.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
    }
}
