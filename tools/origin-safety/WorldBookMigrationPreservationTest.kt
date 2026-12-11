package com.example.chatbar.domain.card

import android.content.ContextWrapper
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.WorldBook
import com.example.chatbar.data.repository.CharacterRepository
import com.example.chatbar.data.repository.WorldBookRepository
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.rules.TestName

class WorldBookMigrationPreservationTest {
    @get:Rule val temp = TemporaryFolder()
    @get:Rule val method = TestName()
    private val json = Json { ignoreUnknownKeys = true }
    private fun book(content: String = "embedded known body") = """{
      "id":"legacy-book","name":"Synthetic book","createdAt":2,"updatedAt":8,
      "sourcePresetKey":"child-world-source","sourcePresetVersion":7,
      "scanDepth":5,"tokenBudget":256,"futureBook":{"number":1e+05,"label":"keep-world"},
      "entries":[{"id":"entry","keys":["synthetic"],"content":"$content",
       "extensions":"{\"syntheticExtension\":true}","futureEntry":{"escaped":"\u0041","keep":true}}]
    }"""
    private fun card(embedded: String = book(), ids: String = "[]", bound: String = "\"legacy-book\"", parent: String = "\"parent-card-source\"") = """{
      "id":"card","name":"Synthetic card","createdAt":1,"updatedAt":9,
      "sourcePresetKey":$parent,"sourcePresetVersion":3,
      "futureRoot":{"number":2e+05,"opaque":"opaque:synthetic"},
      "characters":[{"id":"person","name":"Synthetic person","futurePerson":{"keep":"person"}}],
      "worldBookIds":$ids,"boundWorldBookId":$bound,"characterBook":$embedded
    }"""
    private inner class Fixture(raw: String) {
        val root = temp.newFolder()
        val cardFile = File(root, "entities/character_cards/card.json").apply { parentFile!!.mkdirs(); writeText(raw) }
        val storage = JsonFileStorage(object : ContextWrapper(null) { override fun getFilesDir() = root })
        val cards = CharacterRepository(storage)
        val books = WorldBookRepository(storage)
        fun bookFile(id: String) = File(root, "entities/world_books/$id.json")
        fun dump(label: String) {
            System.getProperty("r07Evidence")?.let { path ->
                val out = File(path, method.methodName + "/" + label).apply { mkdirs() }
                File(out, "card.json").writeBytes(cardFile.readBytes())
                bookFile("unused").parentFile!!.listFiles()?.filter { it.isFile && it.extension == "json" }?.forEach {
                    File(out, it.name).writeBytes(it.readBytes())
                }
            }
        }
        suspend fun migrate() {
            assertNotNull("synthetic source must be readable by the production DTO", cards.getById("card", requireReadable = true))
            dump("before")
            try { WorldBookMigration(storage, cards, books).run() } finally { dump("after-migration") }
        }
        suspend fun extracted(): JsonObject {
            val id = cards.getById("card")!!.worldBookIds.single()
            return json.parseToJsonElement(bookFile(id).readText()).jsonObject
        }
    }
    @Test fun extractionPreservesUnownedCardAndPersonFields(): Unit = runBlocking {
        val raw = card(); val f = Fixture(raw); val before = json.parseToJsonElement(raw).jsonObject
        f.migrate()
        val after = json.parseToJsonElement(f.cardFile.readText()).jsonObject
        assertEquals(before["futureRoot"], after["futureRoot"])
        assertEquals(before.getValue("characters").jsonArray[0].jsonObject["futurePerson"], after.getValue("characters").jsonArray[0].jsonObject["futurePerson"])
        assertTrue(f.cardFile.readText().contains("2e+05"))
        assertNull(f.cards.getById("card")!!.characterBook)
        assertEquals(listOf("legacy-book"), f.cards.getById("card")!!.worldBookIds)
    }
    @Test fun extractedBookAndEntryKeepRawFieldsAndKnownExtensions(): Unit = runBlocking {
        val f = Fixture(card()); val before = json.parseToJsonElement(book()).jsonObject
        f.migrate(); val after = f.extracted()
        assertEquals(before["futureBook"], after["futureBook"])
        assertEquals(before.getValue("entries").jsonArray[0].jsonObject["futureEntry"], after.getValue("entries").jsonArray[0].jsonObject["futureEntry"])
        assertEquals("{\"syntheticExtension\":true}", f.books.getById("legacy-book")!!.entries.single().extensions)
        assertEquals(5, f.books.getById("legacy-book")!!.scanDepth)
        assertEquals(256, f.books.getById("legacy-book")!!.tokenBudget)
    }
    @Test fun explicitWorldBookSourceIsNotReplacedByParentCardSource(): Unit = runBlocking {
        val f = Fixture(card()); f.migrate()
        val actual = f.books.getById("legacy-book")!!
        assertEquals("child-world-source", actual.sourcePresetKey)
        assertEquals(7, actual.sourcePresetVersion)
        assertEquals("parent-card-source", f.cards.getById("card")!!.sourcePresetKey)
    }
    @Test fun migrationThenOrdinarySavesRetainUnownedDataAndApplyEdits(): Unit = runBlocking {
        val raw = card(); val f = Fixture(raw); f.migrate()
        f.cards.save(f.cards.getById("card")!!.copy(name = "Edited card title"))
        val id = f.cards.getById("card")!!.worldBookIds.single()
        f.books.save(f.books.getById(id)!!.copy(name = "Edited book title")); f.dump("after-formal-saves")
        assertEquals("Edited card title", f.cards.getById("card")!!.name)
        assertEquals("Edited book title", f.books.getById(id)!!.name)
        assertEquals(json.parseToJsonElement(raw).jsonObject["futureRoot"], json.parseToJsonElement(f.cardFile.readText()).jsonObject["futureRoot"])
        assertEquals(json.parseToJsonElement(book()).jsonObject["futureBook"], f.extracted()["futureBook"])
    }
    @Test fun boundOnlyNormalizationRetainsRawCardAndStandaloneBooks(): Unit = runBlocking {
        val raw = card(embedded = "null", ids = "[\"book-a\",\"book-a\",\"\"]", bound = "\"book-b\"", parent = "null")
        val f = Fixture(raw)
        f.books.save(WorldBook("book-a", "Synthetic A")); f.books.save(WorldBook("book-b", "Synthetic B"))
        val a = f.bookFile("book-a").readBytes(); val b = f.bookFile("book-b").readBytes()
        f.migrate()
        assertEquals(listOf("book-a", "book-b"), f.cards.getById("card")!!.worldBookIds)
        assertArrayEquals(a, f.bookFile("book-a").readBytes()); assertArrayEquals(b, f.bookFile("book-b").readBytes())
        assertEquals(json.parseToJsonElement(raw).jsonObject["futureRoot"], json.parseToJsonElement(f.cardFile.readText()).jsonObject["futureRoot"])
    }
    @Test fun collisionCopyKeepsNewRawFieldsAndExistingStandaloneBytes(): Unit = runBlocking {
        val f = Fixture(card(parent = "null")); val standalone = book("standalone body")
        f.bookFile("legacy-book").apply { parentFile!!.mkdirs(); writeText(standalone) }
        assertNotNull(f.books.getById("legacy-book", requireReadable = true))
        val old = f.bookFile("legacy-book").readBytes(); f.migrate()
        assertArrayEquals(old, f.bookFile("legacy-book").readBytes())
        val newId = f.cards.getById("card")!!.worldBookIds.single(); assertNotEquals("legacy-book", newId)
        assertEquals("embedded known body", f.books.getById(newId)!!.entries.single().content)
        assertEquals(json.parseToJsonElement(book()).jsonObject["futureBook"], f.extracted()["futureBook"])
    }
    @Test fun noLegacyReferencesMeansNoRewrite(): Unit = runBlocking {
        val raw = card(embedded = "null", bound = "null", parent = "null"); val f = Fixture(raw)
        val bytes = f.cardFile.readBytes(); f.migrate()
        assertArrayEquals(bytes, f.cardFile.readBytes()); assertTrue(f.books.getAll().isEmpty())
    }

    @Test fun ordinaryCardSaveWithoutMigrationRetainsRawFields(): Unit = runBlocking {
        val raw = card(embedded = "null", bound = "null")
        val f = Fixture(raw)
        val value = f.cards.getById("card", requireReadable = true)!!
        f.dump("before-formal-only")
        f.cards.save(value.copy(name = "Independently edited card"))
        f.dump("after-formal-only")
        assertEquals("Independently edited card", f.cards.getById("card")!!.name)
        assertEquals(json.parseToJsonElement(raw).jsonObject["futureRoot"], json.parseToJsonElement(f.cardFile.readText()).jsonObject["futureRoot"])
    }
    @Test fun ordinaryWorldBookSaveWithoutMigrationRetainsRawFields(): Unit = runBlocking {
        val f = Fixture(card(embedded = "null", bound = "null"))
        val raw = book()
        f.bookFile("legacy-book").apply { parentFile!!.mkdirs(); writeText(raw) }
        val value = f.books.getById("legacy-book", requireReadable = true)!!
        f.dump("before-formal-only")
        f.books.save(value.copy(name = "Independently edited book"))
        f.dump("after-formal-only")
        assertEquals("Independently edited book", f.books.getById("legacy-book")!!.name)
        assertEquals(json.parseToJsonElement(raw).jsonObject["futureBook"], json.parseToJsonElement(f.bookFile("legacy-book").readText()).jsonObject["futureBook"])
    }


    @Test fun sameContentWithDifferentExplicitWorldSourceStaysSeparate(): Unit = runBlocking {
        val f = Fixture(card(parent = "null"))
        val standalone = book().replace("child-world-source", "standalone-world-source")
        f.bookFile("legacy-book").apply { parentFile!!.mkdirs(); writeText(standalone) }
        val before = f.bookFile("legacy-book").readBytes()
        f.migrate()
        val id = f.cards.getById("card")!!.worldBookIds.single()
        assertNotEquals("A distinct explicit world-book source cannot be erased by same-body reuse", "legacy-book", id)
        assertEquals("child-world-source", f.books.getById(id)!!.sourcePresetKey)
        assertEquals(7, f.books.getById(id)!!.sourcePresetVersion)
        assertArrayEquals(before, f.bookFile("legacy-book").readBytes())
    }
    @Test fun sameContentAndSameWorldSourceReuseExistingBytes(): Unit = runBlocking {
        val f = Fixture(card())
        f.bookFile("legacy-book").apply { parentFile!!.mkdirs(); writeText(book()) }
        val before = f.bookFile("legacy-book").readBytes()
        f.migrate()
        assertEquals(listOf("legacy-book"), f.cards.getById("card")!!.worldBookIds)
        assertEquals("child-world-source", f.books.getById("legacy-book")!!.sourcePresetKey)
        assertEquals(7, f.books.getById("legacy-book")!!.sourcePresetVersion)
        assertArrayEquals(before, f.bookFile("legacy-book").readBytes())
    }

}
