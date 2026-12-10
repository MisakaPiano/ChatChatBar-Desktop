package com.example.chatbar.data.repository

import android.content.ContextWrapper
import com.example.chatbar.data.local.*
import com.example.chatbar.data.local.entity.*
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** New bounded payload primitives, not a claim that the editor draft calls them yet. */
class WorldBookPayloadFreezeTest {
    @get:Rule val temp=TemporaryFolder()
    private inner class Fixture {
        val root=temp.newFolder();var onFilesDir:(()->Unit)?=null
        val context=object:ContextWrapper(null){override fun getFilesDir():File {onFilesDir?.invoke();return root}}
        val storage=JsonFileStorage(context)
        val raw="""{"id":"w","name":"Source","createdAt":1,"updatedAt":1,"futureRoot":{"raw":2e+05},"entries":[{"id":"repeat","content":"First","futureEntry":{"owner":"left"}},{"id":"repeat","content":"Second","futureEntry":{"owner":"right"}}]}"""
        fun file(type:String,id:String)=File(root,"entities/$type/$id.json")
        fun book()=file("world_books","w").apply{parentFile!!.mkdirs();writeText(raw)}
        fun draft(id:String="world_book_w", extra:String="")=file("edit_drafts",id).apply{
            parentFile!!.mkdirs();writeText("""{"id":"$id","entityType":"WORLD_BOOK","mode":"EDIT","targetId":"w","draftSessionId":"synthetic","createdAt":1,"updatedAt":1,$extra"worldBookPayload":$raw}""")
        }
        fun source(file:File)=EntityEditSource("edit_drafts",file.nameWithoutExtension,
            PreservedEntityJson.rawHash(file),"worldBookPayload")
        fun payload(file:File)=storage.json.parseToJsonElement(file.readText()).jsonObject.getValue("worldBookPayload").jsonObject
        fun owners(book:JsonObject)=book.getValue("entries").jsonArray.map{it.jsonObject.getValue("futureEntry").jsonObject.getValue("owner").jsonPrimitive.content}
        fun plannedDraft(book:WorldBook)=EditorDraft("world_book_w",EditorDraftType.WORLD_BOOK,
            EditorDraftMode.EDIT,targetId="w",draftSessionId="synthetic",worldBookPayload=book,createdAt=1,updatedAt=1)
    }


    @Test fun fieldsAndTheirDeclaredSourcesAreFrozenBeforeAnyPublicationIo():Unit=runBlocking {
        val f=Fixture();val a=f.draft();val b=f.draft("other-draft")
        b.writeText(b.readText().replace("\"left\"","\"borrowed\""))
        val sourceA=f.source(a);val sourceB=f.source(b)
        f.storage.withEntityRepresentations(setOf("edit_drafts")) {
            val payload=read("edit_drafts",sourceA.id,EditorDraft.serializer())!!.worldBookPayload!!
            val renderedA=renderEditedRepresentation(captureEditField(sourceA,EditorDraft.serializer()),payload,payload,
                WorldBook.serializer(),EntityItemOrigins(sourceA,mapOf("/entries" to listOf(0,1))))
            val renderedB=renderEditedRepresentation(captureEditField(sourceB,EditorDraft.serializer()),payload,payload,
                WorldBook.serializer(),EntityItemOrigins(sourceB,mapOf("/entries" to listOf(0,1))))
            val fields=mutableMapOf("worldBookPayload" to renderedA)
            val sources=mutableMapOf("worldBookPayload" to sourceA)
            var accesses=0
            f.onFilesDir={if(++accesses==2){fields["worldBookPayload"]=renderedB;sources["worldBookPayload"]=sourceB}}
            val planned=f.plannedDraft(payload).copy(id="new-synthetic",targetId=null)
            try{publishWithRawFields("edit_drafts",planned.id,planned,EditorDraft.serializer(),null,null,planned,
                fields,fieldSources=sources)}finally{f.onFilesDir=null}
            assertTrue(accesses>=2)
        }
        assertEquals("The original declared source must remain selected",listOf("left","right"),f.owners(f.payload(f.file("edit_drafts","new-synthetic"))))
    }
    @Test fun rowOriginListsAreFrozenBeforeRenderingTouchesTheSource():Unit=runBlocking {
        val f=Fixture();val original=f.book()
        original.writeText(original.readText().replace("Second","First"))
        val record=WorldBookRepository(f.storage).getForEdit("w")!!
        assertEquals(record.value.entries[0],record.value.entries[1])
        val indices=mutableListOf<Int?>(0);val arrays=mutableMapOf("/entries" to indices)
        f.storage.withEntityRepresentations(setOf("world_books","edit_drafts")) {
            f.onFilesDir={indices[0]=1}
            val planned=record.value.copy(entries=listOf(record.value.entries[0]))
            val rendered=try{renderEditedRepresentation(original,record.value,planned,WorldBook.serializer(),
                EntityItemOrigins(record.source,arrays))}finally{f.onFilesDir=null}
            val value=f.storage.json.parseToJsonElement(rendered.readText()).jsonObject
            assertEquals("The original row proof must not change while rendering",listOf("left"),f.owners(value))
        }
    }
}
