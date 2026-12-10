package com.example.chatbar.data.repository

import android.content.ContextWrapper
import com.example.chatbar.data.local.*
import com.example.chatbar.data.local.entity.*
import com.example.chatbar.domain.draft.EditorDraftSnapshots
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real repository and snapshot entry points. Occupied destination is not a new
 * product defect: prove that refusal retains both current raw representations. */
class WorldBookOccupiedDraftSlotTest {
    @get:Rule val temp=TemporaryFolder()
    private inner class Fixture {
        val root=temp.newFolder()
        val context=object:ContextWrapper(null){override fun getFilesDir()=root}
        val storage=JsonFileStorage(context)
        val drafts=EditorDraftRepository(storage)
        val raw="""{"id":"w","name":"Source","createdAt":1,"updatedAt":1,"futureRoot":{"raw":2e+05},"entries":[{"id":"repeat","content":"First","futureEntry":{"owner":"left"}},{"id":"repeat","content":"Second","futureEntry":{"owner":"right"}}]}"""
        fun file(type:String,id:String)=File(root,"entities/$type/$id.json")
        fun book()=file("world_books","w").apply{parentFile!!.mkdirs();writeText(raw)}
        fun sourceDraft()=file("edit_drafts","world_book_w").apply{
            parentFile!!.mkdirs();writeText("""{"id":"world_book_w","entityType":"WORLD_BOOK","mode":"EDIT","targetId":"w","draftSessionId":"source-session","createdAt":1,"updatedAt":1,"futureWrapper":{"raw":7e+02},"worldBookPayload":$raw}""")
        }
        fun occupied()=file("edit_drafts","world_book_new").apply{
            parentFile!!.mkdirs();writeText("""{"id":"world_book_new","entityType":"WORLD_BOOK","mode":"CREATE","draftSessionId":"other-session","createdAt":2,"updatedAt":2,"futureWrapper":{"raw":9e+02},"worldBookPayload":${raw.replace("Source","Other independent draft")}}""")
        }
        fun disk()=file("edit_drafts","world_book_new").parentFile!!.listFiles()!!.associate{it.name to it.readBytes().toList()}
    }
    @Test fun movingRetainedRawDraftToOccupiedNewSlotKeepsBothDraftsAndSnapshot():Unit=runBlocking {
        val f=Fixture();f.sourceDraft();f.occupied()
        val record=f.drafts.getForEdit("world_book_w")!!
        val snapshots=EditorDraftSnapshots().apply{current=record.value;rememberSource(record)}
        val planned=record.value.copy(id="ignored-input",targetId=null,mode=EditorDraftMode.CREATE,
            worldBookPayload=record.value.worldBookPayload!!.copy(name="Attempted new slot"))
        val bytes=f.disk();val warm=f.drafts.getAll()
        val result=snapshots.saveWorldBook(f.drafts,planned,record.value,
            EntityItemOrigins(record.source.copy(payloadField="worldBookPayload"),mapOf("/entries" to listOf(0,1)))){}
        assertNull("Occupied destination must not be replaced",result)
        assertEquals(record.value,snapshots.current)
        assertEquals(bytes,f.disk());assertEquals(warm,f.drafts.getAll())
        assertEquals(warm,EditorDraftRepository(JsonFileStorage(f.context)).getAll())
        assertFalse(f.file("edit_drafts","world_book_new").parentFile!!.listFiles()!!.any{it.extension=="tmp"})
        assertFalse(f.file("world_books","w").exists())
    }
    @Test fun brandNewKnownDraftCannotReplaceAnOccupiedNewSlot():Unit=runBlocking {
        val f=Fixture();f.occupied();val bytes=f.disk();val warm=f.drafts.getAll()
        val payload=f.storage.json.decodeFromString(WorldBook.serializer(),f.raw)
        val draft=f.drafts.worldBookDraft(null,"new-session",payload,null)
        assertNull(f.drafts.saveWorldBookRepresentation(draft,null,null,null))
        assertEquals(bytes,f.disk());assertEquals(warm,f.drafts.getAll())
        assertEquals(warm,EditorDraftRepository(JsonFileStorage(f.context)).getAll())
    }
    @Test fun newRawDraftWithLiveBookOriginsCannotReplaceAnOccupiedNewSlot():Unit=runBlocking {
        val f=Fixture();val original=f.book();f.occupied()
        val source=WorldBookRepository(f.storage).getForEdit("w")!!
        val bytes=f.disk();val bookBytes=original.readBytes();val warm=f.drafts.getAll()
        val draft=f.drafts.worldBookDraft(null,"new-raw-session",source.value.copy(name="Attempted raw copy"),source.value)
        assertNull(f.drafts.saveWorldBookRepresentation(draft,null,null,
            EntityItemOrigins(source.source,mapOf("/entries" to listOf(0,1)))))
        assertEquals(bytes,f.disk());assertArrayEquals(bookBytes,original.readBytes())
        assertEquals(warm,f.drafts.getAll())
        assertEquals(warm,EditorDraftRepository(JsonFileStorage(f.context)).getAll())
    }
}
