package com.example.chatbar.domain.card

import android.content.ContextWrapper
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.repository.CharacterRepository
import com.example.chatbar.data.repository.WorldBookRepository
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class R07WorldMigrationDeclaredAliasBoundaryTest {
    @get:Rule val temp=TemporaryFolder()
    private inner class Fixture(val inline:String) {
        val root=temp.newFolder()
        val context=object:ContextWrapper(null){override fun getFilesDir():File=root}
        val storage=JsonFileStorage(context);val cards=CharacterRepository(storage);val books=WorldBookRepository(storage)
        val raw="""{"id":"c","name":"C","createdAt":1,"updatedAt":2,"futureCard":5e+05,"characterBook":$inline}"""
        val card=File(root,"entities/character_cards/c.json").apply{parentFile!!.mkdirs();writeText(raw)}
        val existing=File(root,"entities/world_books/w.json")
        suspend fun run()=WorldBookMigration(storage,cards,books).run()
    }

    @Test fun escapedDeclaredMemberStillRequiresUniqueSourceProof():Unit=runBlocking {
        val e="""[{"id":"e","content":"A"}]"""
        val inline="""{"id":"w","name":"W","createdAt":1,"updatedAt":1,"entries":$e,"entr\u0069es":$e}"""
        val f=Fixture(inline)
        f.existing.apply{parentFile!!.mkdirs();writeText(inline.replace("entr\\u0069es","entries"))}
        assertEquals("Both real serializer inputs must be readable and DTO-equivalent",f.cards.getById("c",true)!!.characterBook,f.books.getById("w",true))
        val original=f.existing.readBytes()
        val state=File(f.root,"entities/world_book_migration_state.json")
        val previous="""{"lastRunAt":1,"migratedCharacters":8,"future":"keep alias source"}""";state.writeText(previous)
        val error=runCatching{f.run()}.exceptionOrNull()
        assertTrue("Escaped spelling must not bypass declared source uniqueness: $error",error is IOException)
        assertEquals(f.raw,f.card.readText());assertArrayEquals(original,f.existing.readBytes())
        assertEquals(previous,state.readText());assertEquals(1,f.books.getAll().size)
        assertNotNull(CharacterRepository(JsonFileStorage(f.context)).getById("c",true)!!.characterBook)
    }

    @Test fun opaqueObjectsWithRepeatedDeclaredWordsAreNotReinterpreted():Unit=runBlocking {
        val opaque="""{"entries":[{"id":"x"}],"entries":[{"id":"y"}],"id":"shadow-a","id":"shadow-b"}"""
        val inline="""{"id":"w","name":"W","createdAt":1,"updatedAt":1,"future":$opaque,"entries":[{"id":"e","content":"A","futureEntry":$opaque}]}"""
        val f=Fixture(inline);f.run()
        assertTrue(f.existing.isFile)
        val written=f.existing.readText()
        assertTrue(written.contains("\"future\":$opaque"));assertTrue(written.contains("\"futureEntry\":$opaque"))
        assertEquals("A",f.books.getById("w",true)!!.entries.single().content)
        assertNull(f.cards.getById("c",true)!!.characterBook)
        assertEquals(listOf("w"),f.cards.getById("c",true)!!.worldBookIds)
        assertTrue(f.card.readText().contains("5e+05"))
        assertEquals(f.books.getAll(),WorldBookRepository(JsonFileStorage(f.context)).getAll())
    }
}
