package com.example.chatbar.domain.card

import android.content.ContextWrapper
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.WorldBook
import com.example.chatbar.data.repository.CharacterRepository
import com.example.chatbar.data.repository.WorldBookRepository
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class R07WorldMigrationOwnedMetadataBoundaryTest {
    @get:Rule val temp=TemporaryFolder()
    private inner class Fixture(val inline:String) {
        val root=temp.newFolder()
        val context=object:ContextWrapper(null){override fun getFilesDir():File=root}
        val storage=JsonFileStorage(context);val cards=CharacterRepository(storage);val books=WorldBookRepository(storage)
        val raw="""{"id":"c","name":"C","createdAt":1,"updatedAt":2,"futureCard":2e+05,"characterBook":$inline}"""
        val card=File(root,"entities/character_cards/c.json").apply{parentFile!!.mkdirs();writeText(raw)}
        val existing=File(root,"entities/world_books/w.json")
        suspend fun run()=WorldBookMigration(storage,cards,books).run()
        suspend fun id()=cards.getById("c",true)!!.worldBookIds.single()
        suspend fun assertCopiedAndStable(token:String) {
            val original=existing.readBytes();run();val id=id();assertNotEquals("w",id)
            val file=File(existing.parentFile,"$id.json");val copied=file.readBytes()
            assertTrue(file.readText().contains(token));assertArrayEquals(original,existing.readBytes())
            assertTrue(card.readText().contains("2e+05"))
            card.writeText(raw)
            val cold=JsonFileStorage(context);val coldCards=CharacterRepository(cold);val coldBooks=WorldBookRepository(cold)
            WorldBookMigration(cold,coldCards,coldBooks).run()
            assertEquals(listOf(id),coldCards.getById("c",true)!!.worldBookIds)
            assertEquals(2,coldBooks.getAll().size)
            assertArrayEquals(copied,file.readBytes());assertArrayEquals(original,existing.readBytes())
        }
    }

    @Test fun blankNameFallbackCanReuseTheCorrectExistingNamedBook():Unit=runBlocking {
        val f=Fixture("""{"id":"w","name":"","entries":[],"createdAt":1,"updatedAt":1}""")
        f.books.save(WorldBook("w","C 世界书",createdAt=1,updatedAt=1))
        val before=f.existing.readBytes();f.run()
        assertEquals("w",f.id());assertArrayEquals(before,f.existing.readBytes())
        assertEquals("C 世界书",f.books.getById("w",true)!!.name)
        assertEquals("C",f.cards.getById("c",true)!!.name)
        assertTrue(f.card.readText().contains("2e+05"))
    }

    @Test fun extraDeclaredDefaultsInTargetDoNotBlockSourceOmissions():Unit=runBlocking {
        val f=Fixture("""{"id":"w","name":"W","entries":[],"createdAt":1,"updatedAt":1}""")
        f.existing.apply{parentFile!!.mkdirs();writeText("""{"id":"w","name":"W","description":"","entries":[],"createdAt":1,"updatedAt":1}""")}
        assertTrue(f.existing.readText().contains("\"description\":\"\""))
        assertEquals(f.cards.getById("c",true)!!.characterBook,f.books.getById("w",true))
        val before=f.existing.readBytes();f.run()
        assertEquals("w",f.id());assertArrayEquals(before,f.existing.readBytes())
        assertEquals(1,f.books.getAll().size)
    }

    @Test fun explicitNonownedNullCannotBeConsumedByATargetOmission():Unit=runBlocking {
        val f=Fixture("""{"id":"w","name":"W","entries":[],"tokenBudget":null,"createdAt":1,"updatedAt":1}""")
        f.existing.apply{parentFile!!.mkdirs();writeText("""{"id":"w","name":"W","entries":[],"createdAt":1,"updatedAt":1}""")}
        assertEquals(f.cards.getById("c",true)!!.characterBook,f.books.getById("w",true))
        f.assertCopiedAndStable("\"tokenBudget\":null")
    }

    @Test fun explicitNonownedEmptyArrayCannotBeConsumedByATargetOmission():Unit=runBlocking {
        val f=Fixture("""{"id":"w","name":"W","entries":[],"createdAt":1,"updatedAt":1}""")
        f.existing.apply{parentFile!!.mkdirs();writeText("""{"id":"w","name":"W","createdAt":1,"updatedAt":1}""")}
        assertEquals(f.cards.getById("c",true)!!.characterBook,f.books.getById("w",true))
        f.assertCopiedAndStable("\"entries\":[]")
    }
}
