package com.example.chatbar.domain.card

import android.content.ContextWrapper
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.WorldBook
import com.example.chatbar.data.repository.WorldBookRepository
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RepeatedWorldBookItemOriginTest {
    @get:Rule val temp = TemporaryFolder()
    private inner class Fixture(val withUnique: Boolean = false) {
        val root = temp.newFolder()
        val storage = JsonFileStorage(object : ContextWrapper(null) { override fun getFilesDir() = root })
        val books = WorldBookRepository(storage)
        val file = File(root, "entities/world_books/w.json").apply {
            parentFile!!.mkdirs()
            val unique = if (withUnique) """{"id":"unique","content":"U","future":{"owner":"unique"}},""" else ""
            writeText("""{"id":"w","name":"W","entries":[$unique
              {"id":"e","content":"A","future":{"owner":"left"}},
              {"id":"e","content":"B","future":{"owner":"right"}}]}""")
        }
        fun owners(): List<String> = storage.json.parseToJsonElement(file.readText()).jsonObject.getValue("entries")
            .jsonArray.map { it.jsonObject.getValue("future").jsonObject.getValue("owner").jsonPrimitive.content }
    }

    @Test fun editFirstThenDeleteSecondCannotUseTheDeletedItemsMatchingBodyAsProof(): Unit = runBlocking {
        val f = Fixture()
        val before = f.file.readBytes()
        val book = f.books.getById("w", requireReadable = true)!!
        val planned = book.copy(entries = listOf(book.entries[0].copy(content = "B")))
        val failure = runCatching { f.books.save(planned) }.exceptionOrNull()
        assertTrue("An unproven duplicate-ID edit must not publish deleted owner: actual=${f.owners()}", failure is IOException)
        assertArrayEquals("Rejected edit must preserve the full original representation", before, f.file.readBytes())
        assertEquals(listOf("left", "right"), f.owners())
        assertTrue(f.file.parentFile!!.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
    }

    @Test fun titleOnlyEditDoesNotBanReadableOldDuplicateIds(): Unit = runBlocking {
        val f = Fixture()
        val book = f.books.getById("w", requireReadable = true)!!
        f.books.save(book.copy(name = "Renamed"))
        assertEquals("Renamed", f.books.getById("w", requireReadable = true)!!.name)
        assertEquals(listOf("left", "right"), f.owners())
    }

    @Test fun unchangedDuplicateSequenceSurvivesAnIndependentUniqueItemEditAndMove(): Unit = runBlocking {
        val f = Fixture(withUnique = true)
        val book = f.books.getById("w", requireReadable = true)!!
        f.books.save(book.copy(entries = listOf(book.entries[1], book.entries[2], book.entries[0].copy(content = "U edited"))))
        assertEquals(listOf("left", "right", "unique"), f.owners())
        val actual = f.books.getById("w", requireReadable = true)!!
        assertEquals(listOf("A", "B", "U edited"), actual.entries.map { it.content })
    }

    @Test fun introducingASecondUseOfAnOldIdCannotAssignItsUnknownDataByNewOrder(): Unit = runBlocking {
        val f = Fixture(withUnique = true)
        val original = f.file.readBytes()
        val book = f.books.getById("w", requireReadable = true)!!
        val unique = book.entries[0]
        val failure = runCatching { f.books.save(book.copy(entries = listOf(
            unique.copy(content = "new duplicate"), unique, book.entries[1], book.entries[2]
        ))) }.exceptionOrNull()
        assertTrue("A new duplicate must not acquire the existing item's payload", failure is IOException)
        assertArrayEquals(original, f.file.readBytes())
    }

    @Test fun identicalModeledDuplicatesKeepTheirSeparatePayloadsOnATitleChange(): Unit = runBlocking {
        val f = Fixture()
        f.file.writeText(f.file.readText().replace("\"content\":\"B\"", "\"content\":\"A\""))
        val book = f.books.getById("w", requireReadable = true)!!
        f.books.save(book.copy(name = "Changed title"))
        assertEquals(listOf("left", "right"), f.owners())
        assertEquals("Changed title", f.books.getById("w", requireReadable = true)!!.name)
    }

    @Test fun deletingTheWholeGroupDoesNotRestoreItsUnknownData(): Unit = runBlocking {
        val f = Fixture(withUnique = true)
        val book = f.books.getById("w", requireReadable = true)!!
        f.books.save(book.copy(entries = listOf(book.entries[0])))
        assertEquals(listOf("unique"), f.owners())
        assertEquals(listOf("unique"), f.books.getById("w", requireReadable = true)!!.entries.map { it.id })
    }

    @Test fun repeatedIdsWithoutUnknownPayloadRemainNormallyEditable(): Unit = runBlocking {
        val f = Fixture()
        f.file.writeText("""{"id":"w","name":"W","entries":[{"id":"e","content":"A"},{"id":"e","content":"B"}]}""")
        val book = f.books.getById("w", requireReadable = true)!!
        f.books.save(book.copy(entries = listOf(book.entries[0].copy(content = "B"))))
        assertEquals(listOf("B"), f.books.getById("w", requireReadable = true)!!.entries.map { it.content })
    }
}
