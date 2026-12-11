package com.example.chatbar.domain.card

import android.content.ContextWrapper
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.repository.CharacterRepository
import com.example.chatbar.data.repository.WorldBookRepository
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class R07WorldMigrationAmbiguousContainerTest {
    @get:Rule val temp=TemporaryFolder()
    private val entry="""{"id":"e","content":"A"}"""
    private val lastEntry="""{"id":"e","content":"Z"}"""
    private fun book(fields:String)= """{"id":"w","name":"W","createdAt":1,"updatedAt":1,$fields}"""
    private inner class Fixture(val inline:String, standalone:String?) {
        val root=temp.newFolder()
        val context=object:ContextWrapper(null){override fun getFilesDir():File=root}
        val storage=JsonFileStorage(context)
        val cards=CharacterRepository(storage);val books=WorldBookRepository(storage)
        val raw="""{"id":"c","name":"C","createdAt":1,"updatedAt":2,"characterBook":$inline}"""
        val card=File(root,"entities/character_cards/c.json").apply{parentFile!!.mkdirs();writeText(raw)}
        val existing=File(root,"entities/world_books/w.json")
        init {if(standalone!=null){existing.parentFile!!.mkdirs();existing.writeText(standalone)}}
        suspend fun run()=WorldBookMigration(storage,cards,books).run()
        suspend fun id()=cards.getById("c",true)!!.worldBookIds.single()
    }

    @Test fun duplicateDeclaredArrayBoundariesMustNotDisappearThroughFlatReuse():Unit=runBlocking {
        val inline=book("\"entries\":[$entry],\"entries\":[$entry,$entry],\"entries\":[$lastEntry]")
        val other=book("\"entries\":[$entry,$entry],\"entries\":[$entry],\"entries\":[$lastEntry]")
        val f=Fixture(inline,other)
        val before=f.existing.readBytes()
        // Equal with both last-value and concatenating collection decoders.
        assertEquals("The counter must first be DTO-equivalent",f.cards.getById("c",true)!!.characterBook,f.books.getById("w",true))
        val state=File(f.root,"entities/world_book_migration_state.json")
        val stateRaw="""{"lastRunAt":1,"migratedCharacters":9,"future":"keep ambiguous input"}""";state.writeText(stateRaw)
        val error=runCatching{f.run()}.exceptionOrNull()
        val consumed=f.cards.getById("c",true)!!.characterBook==null
        println("R07_AMBIGUOUS_OBSERVATION sourceConsumed=$consumed error=${error?.javaClass?.name} bindings=${f.cards.getById("c",true)!!.worldBookIds}")
        if(consumed) {
            val id=f.id();assertNotEquals("Different non-owned container topology cannot be silently consumed by reuse","w",id)
            assertEquals(inline,File(f.existing.parentFile,"$id.json").readText())
        } else {
            assertTrue("An unprovable source must fail explicitly, not report success: $error",error is IOException)
            assertEquals(f.raw,f.card.readText());assertEquals(stateRaw,state.readText())
            assertEquals(1,f.books.getAll().size)
            assertNotNull(CharacterRepository(JsonFileStorage(f.context)).getById("c",true)!!.characterBook)
        }
        assertArrayEquals(before,f.existing.readBytes())
    }

    @Test fun ambiguousStoredCandidateDoesNotBlockHealthySourceCreation():Unit=runBlocking {
        val inline=book("\"entries\":[$entry]")
        val other=inline.replace("\"createdAt\":1","\"createdAt\":1,\"createdAt\":1")
        val f=Fixture(inline,other);val before=f.existing.readBytes()
        f.run();val id=f.id()
        assertArrayEquals(before,f.existing.readBytes())
        assertNull(f.cards.getById("c",true)!!.characterBook)
        val actual=f.books.getById(id,true)!!
        assertEquals("A",actual.entries.single().content)
        assertEquals(if(id=="w")1 else 2,f.books.getAll().size)
    }

    @Test fun repeatedUnknownMembersAndRepeatedEntryIdsStillTransferIntact():Unit=runBlocking {
        val inline=book("\"future\":1e+05,\"future\":2e+05,\"entries\":[{\"id\":\"e\",\"content\":\"A\",\"futureEntry\":\"first\"},{\"id\":\"e\",\"content\":\"B\",\"futureEntry\":\"second\"}]")
        val f=Fixture(inline,null);f.run()
        assertEquals("w",f.id())
        val written=f.existing.readText()
        assertTrue(written.contains("\"future\":1e+05"));assertTrue(written.contains("\"future\":2e+05"))
        assertEquals(2,Regex("\\\"future\\\"\\s*:").findAll(written).count())
        val entries=f.storage.json.parseToJsonElement(written).jsonObject.getValue("entries").jsonArray
        assertEquals(listOf("first","second"),entries.map{it.jsonObject.getValue("futureEntry").jsonPrimitive.content})
        assertEquals(listOf("e","e"),f.books.getById("w",true)!!.entries.map{it.id})
        assertEquals(listOf("A","B"),f.books.getById("w",true)!!.entries.map{it.content})
        assertNull(f.cards.getById("c",true)!!.characterBook)
    }
}
