package com.example.chatbar.domain.card

import android.content.ContextWrapper
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.repository.CharacterRepository
import com.example.chatbar.data.repository.WorldBookRepository
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class R07WorldMigrationScalarRepresentationTest {
    @get:Rule val temp = TemporaryFolder()
    private fun book(description: String="\"A\"", content: String="\"A\"", name: String="\"A\"") =
        """{"id":"w","name":$name,"description":$description,"entries":[{"id":"e","content":$content}],"createdAt":1,"updatedAt":1}"""
    private inner class Fixture(val inline: String) {
        val root=temp.newFolder()
        val context=object:ContextWrapper(null){override fun getFilesDir():File=root}
        val storage=JsonFileStorage(context)
        val cards=CharacterRepository(storage)
        val books=WorldBookRepository(storage)
        val cardRaw="""{"id":"c","name":"C","createdAt":1,"updatedAt":2,"characterBook":$inline}"""
        val cardFile=File(root,"entities/character_cards/c.json").apply{parentFile!!.mkdirs();writeText(cardRaw)}
        val existing=File(root,"entities/world_books/w.json").apply{parentFile!!.mkdirs();writeText(book())}
        val existingBytes=existing.readBytes()
        fun file(id:String)=File(existing.parentFile,"$id.json")
        suspend fun run()=WorldBookMigration(storage,cards,books).run()
        suspend fun id()=cards.getById("c",true)!!.worldBookIds.single()
        suspend fun assertCopied(token:String):String {
            run()
            assertArrayEquals(existingBytes,existing.readBytes())
            val id=id();assertNotEquals("An unchanged declared scalar representation must not be consumed by DTO-only reuse","w",id)
            assertTrue("The source scalar token must survive in the actual separate file",file(id).readText().contains(token))
            assertNull(cards.getById("c",true)!!.characterBook)
            return id
        }
    }

    @Test fun escapedDescriptionIsNotConsumedByLiteralEquivalentBook():Unit=runBlocking {
        Fixture(book(description="\"\\u0041\"")).assertCopied("\"description\":\"\\u0041\"")
    }

    @Test fun escapedEntryContentIsNotConsumedByLiteralEquivalentBook():Unit=runBlocking {
        Fixture(book(content="\"\\u0041\"")).assertCopied("\"content\":\"\\u0041\"")
    }

    @Test fun unchangedNonblankNameKeepsItsOwnScalarRepresentation():Unit=runBlocking {
        Fixture(book(name="\"\\u0041\"")).assertCopied("\"name\":\"\\u0041\"")
    }

    @Test fun identicalScalarRepresentationsStillReuseExistingBytes():Unit=runBlocking {
        val f=Fixture(book());f.run()
        assertEquals("w",f.id());assertArrayEquals(f.existingBytes,f.existing.readBytes())
        assertEquals(1,f.books.getAll().size)
    }

    @Test fun occupiedCopyAndColdRetryKeepTheEscapedSourceWithoutEndlessCopies():Unit=runBlocking {
        val f=Fixture(book(description="\"\\u0041\""))
        val first=f.assertCopied("\"description\":\"\\u0041\"")
        f.file(first).writeText(f.file(first).readText().replace("\"description\":\"\\u0041\"","\"description\":\"occupied\""))
        val occupied=f.file(first).readBytes()
        f.cardFile.writeText(f.cardRaw)
        val coldStorage=JsonFileStorage(f.context);val cards=CharacterRepository(coldStorage);val books=WorldBookRepository(coldStorage)
        WorldBookMigration(coldStorage,cards,books).run()
        val second=cards.getById("c",true)!!.worldBookIds.single()
        assertNotEquals("w",second);assertNotEquals(first,second)
        val secondBytes=f.file(second).readBytes()
        assertTrue(secondBytes.toString(Charsets.UTF_8).contains("\"description\":\"\\u0041\""))
        val entries=books.getById(second,true)!!.entries.map{it.id}
        f.cardFile.writeText(f.cardRaw)
        val againStorage=JsonFileStorage(f.context);val againCards=CharacterRepository(againStorage);val againBooks=WorldBookRepository(againStorage)
        WorldBookMigration(againStorage,againCards,againBooks).run()
        assertEquals(listOf(second),againCards.getById("c",true)!!.worldBookIds)
        assertEquals(entries,againBooks.getById(second,true)!!.entries.map{it.id})
        assertEquals(3,againBooks.getAll().size)
        assertArrayEquals(occupied,f.file(first).readBytes());assertArrayEquals(secondBytes,f.file(second).readBytes())
        assertArrayEquals(f.existingBytes,f.existing.readBytes())
    }
}
