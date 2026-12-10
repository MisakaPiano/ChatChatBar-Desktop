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
class WorldBookPayloadAuthorityTest {
    @get:Rule val temp=TemporaryFolder()
    private inner class Fixture {
        val root=temp.newFolder();val context=object:ContextWrapper(null){override fun getFilesDir()=root}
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


    @Test fun bareSameDtoPayloadCannotBeSplicedWithoutADeclaredSourceProof():Unit=runBlocking {
        val f=Fixture();val a=f.draft();val b=f.draft("other-draft")
        b.writeText(b.readText().replace("\"left\"","\"borrowed\""))
        val bytes=a.readBytes();val sourceB=f.source(b)
        val error=runCatching {
            f.storage.withEntityRepresentations(setOf("edit_drafts")) {
                val before=read("edit_drafts",a.nameWithoutExtension,EditorDraft.serializer())!!
                val captured=captureEditField(sourceB,EditorDraft.serializer())
                publishWithRawFields("edit_drafts",before.id,before,EditorDraft.serializer(),a,before,before,
                    mapOf("worldBookPayload" to captured))
            }
        }.exceptionOrNull()
        assertNotNull("Bare same-DTO raw file must not authorize publishing opaque data",error)
        assertArrayEquals(bytes,a.readBytes())
    }
    @Test fun undeclaredFutureMemberCannotBeCapturedAsAnEditorPayload():Unit=runBlocking {
        val f=Fixture();val original=f.draft(extra="\"futurePayload\":"+f.raw+",")
        val bytes=original.readBytes();val source=f.source(original).copy(payloadField="futurePayload")
        val error=runCatching{f.storage.withEntityRepresentations(setOf("edit_drafts")){
            captureEditField(source,EditorDraft.serializer())
        }}.exceptionOrNull()
        assertNotNull("Only a serializer-declared source field may authorize an editor payload",error)
        assertArrayEquals(bytes,original.readBytes())
    }
}
