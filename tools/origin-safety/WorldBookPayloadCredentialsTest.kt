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
class WorldBookPayloadCredentialsTest {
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

    @Test fun newDraftGetsTheRenderedPayloadWithoutChangingItsOriginalBook():Unit=runBlocking {
        val f=Fixture();val original=f.book();val bytes=original.readBytes()
        val record=WorldBookRepository(f.storage).getForEdit("w")!!
        val book=record.value.copy(entries=listOf(record.value.entries[0].copy(content="Second")))
        val draft=f.plannedDraft(book)
        f.storage.withEntityRepresentations(setOf("world_books","edit_drafts")) {
            val rendered=renderEditedRepresentation(sourceFile(record.source),record.value,book,WorldBook.serializer(),
                EntityItemOrigins(record.source,mapOf("/entries" to listOf(0))))
            publishWithRawFields("edit_drafts",draft.id,draft,EditorDraft.serializer(),null,null,draft,
                mapOf("worldBookPayload" to rendered),
                fieldSources=mapOf("worldBookPayload" to record.source))
        }
        val target=f.file("edit_drafts",draft.id)
        assertEquals(draft,f.storage.loadEntity("edit_drafts",draft.id,EditorDraft.serializer(),requireReadable=true))
        assertEquals(listOf("left"),f.owners(f.payload(target)))
        assertTrue(target.readText().contains("\"raw\":2e+05"))
        assertArrayEquals(bytes,original.readBytes())
        assertTrue(File(f.root,".entity-representation-staging").listFiles().orEmpty().isEmpty())
    }

    @Test fun updatingDraftPayloadDoesNotRewriteUnrelatedOpaqueWrapperData():Unit=runBlocking {
        val f=Fixture();f.book()
        val originalDraft=f.draft(extra="\"futureWrapper\":{\"raw\":\"\\u0041\"},")
        val source=WorldBookRepository(f.storage).getForEdit("w")!!
        val book=source.value.copy(entries=listOf(source.value.entries[0].copy(content="Second")))
        f.storage.withEntityRepresentations(setOf("world_books","edit_drafts")) {
            val before=read("edit_drafts","world_book_w",EditorDraft.serializer())!!
            val draft=before.copy(worldBookPayload=book,updatedAt=2)
            val rendered=renderEditedRepresentation(sourceFile(source.source),source.value,book,WorldBook.serializer(),
                EntityItemOrigins(source.source,mapOf("/entries" to listOf(0))))
            publishWithRawFields("edit_drafts",draft.id,draft,EditorDraft.serializer(),originalDraft,before,
                draft.copy(worldBookPayload=before.worldBookPayload),mapOf("worldBookPayload" to rendered),
                fieldSources=mapOf("worldBookPayload" to source.source),
                containerSource=EntityEditSource("edit_drafts",before.id,PreservedEntityJson.rawHash(originalDraft)))
        }
        assertTrue(originalDraft.readText().contains("\"raw\":\"\\u0041\""))
        assertEquals(listOf("left"),f.owners(f.payload(originalDraft)))
    }

    @Test fun aColdRetainedDraftCanPublishANewBookWithoutTheDeletedSource():Unit=runBlocking {
        val f=Fixture();val original=f.draft();val bytes=original.readBytes();val source=f.source(original)
        assertFalse(f.file("world_books","w").exists())
        f.storage.withEntityRepresentations(setOf("world_books","edit_drafts")) {
            val before=read("edit_drafts",source.id,EditorDraft.serializer())!!.worldBookPayload!!
            val planned=before.copy(id="copy",name="Copy")
            val captured=captureEditField(source,EditorDraft.serializer())
            val rendered=renderEditedRepresentation(captured,before,planned,WorldBook.serializer(),
                EntityItemOrigins(source,mapOf("/entries" to listOf(0,1))))
            publish("world_books","copy",planned,WorldBook.serializer(),rendered,planned,
                requireMissing=true,preserveAllUnowned=true)
        }
        val result=f.storage.json.parseToJsonElement(f.file("world_books","copy").readText()).jsonObject
        assertEquals("copy",result.getValue("id").jsonPrimitive.content)
        assertEquals(listOf("left","right"),f.owners(result));assertNotNull(result["futureRoot"])
        assertArrayEquals(bytes,original.readBytes())
    }

    @Test fun anotherDraftCannotAuthorizeCapturedRowsEvenWhenTheKnownPayloadMatches():Unit=runBlocking {
        val f=Fixture();val a=f.draft();val b=f.draft("other-draft");val bytes=a.readBytes()
        val sourceA=f.source(a);val sourceB=f.source(b)
        val error=runCatching {
            f.storage.withEntityRepresentations(setOf("edit_drafts")) {
                val captured=captureEditField(sourceA,EditorDraft.serializer())
                val before=read("edit_drafts",sourceA.id,EditorDraft.serializer())!!.worldBookPayload!!
                renderEditedRepresentation(captured,before,before.copy(name="Edited"),WorldBook.serializer(),
                    EntityItemOrigins(sourceB,mapOf("/entries" to listOf(0,1))))
            }
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException);assertArrayEquals(bytes,a.readBytes())
    }

    @Test fun aChangedCapturedFileIsNotAcceptedAsTheVerifiedOriginalPayload():Unit=runBlocking {
        val f=Fixture();val original=f.draft();val source=f.source(original);val bytes=original.readBytes()
        val error=runCatching {
            f.storage.withEntityRepresentations(setOf("edit_drafts")) {
                val captured=captureEditField(source,EditorDraft.serializer())
                val before=read("edit_drafts",source.id,EditorDraft.serializer())!!.worldBookPayload!!
                captured.writeText(f.raw.replace("\"left\"","\"borrowed\""))
                renderEditedRepresentation(captured,before,before,WorldBook.serializer(),
                    EntityItemOrigins(source,mapOf("/entries" to listOf(0,1))))
            }
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException);assertArrayEquals(bytes,original.readBytes())
    }

    @Test fun actualDraftPublicationCancellationKeepsTheWholePublishedPayload():Unit=runBlocking {
        val f=Fixture();val original=f.book();val bytes=original.readBytes()
        val record=WorldBookRepository(f.storage).getForEdit("w")!!
        val draft=f.plannedDraft(record.value)
        val observed=AtomicBoolean(false)
        val publishing=launch(start=CoroutineStart.LAZY) {
            f.storage.withEntityRepresentations(setOf("world_books","edit_drafts")) {
                val rendered=renderEditedRepresentation(sourceFile(record.source),record.value,record.value,
                    WorldBook.serializer(),EntityItemOrigins(record.source,mapOf("/entries" to listOf(0,1))))
                publishWithRawFields("edit_drafts",draft.id,draft,EditorDraft.serializer(),null,null,draft,
                    mapOf("worldBookPayload" to rendered),
                    fieldSources=mapOf("worldBookPayload" to record.source))
            }
        }
        val observer=launch(Dispatchers.Unconfined) {
            f.storage.observeAll("edit_drafts",EditorDraft.serializer()).collect {
                if(it.any{value->value.id==draft.id}&&observed.compareAndSet(false,true)) {
                    assertEquals(listOf("left","right"),f.owners(f.payload(f.file("edit_drafts",draft.id))))
                    publishing.cancel(CancellationException("cancel at actual complete draft publication"))
                }
            }
        }
        try{publishing.start();withTimeout(15_000){publishing.join()}}finally{observer.cancelAndJoin()}
        assertTrue(observed.get());assertTrue(publishing.isCancelled)
        assertEquals(listOf("left","right"),f.owners(f.payload(f.file("edit_drafts",draft.id))))
        assertArrayEquals(bytes,original.readBytes())
        assertTrue(File(f.root,".entity-representation-staging").listFiles().orEmpty().isEmpty())
    }

    @Test fun renderedSameDtoFromAnotherDraftCannotSatisfyTheDeclaredSource():Unit=runBlocking {
        val f=Fixture();val a=f.draft();val b=f.draft("other-draft")
        b.writeText(b.readText().replace("\"left\"","\"borrowed\""))
        val sourceA=f.source(a);val sourceB=f.source(b);val bytes=a.readBytes()
        val error=runCatching {f.storage.withEntityRepresentations(setOf("edit_drafts")) {
            val before=read("edit_drafts",a.nameWithoutExtension,EditorDraft.serializer())!!
            val captured=captureEditField(sourceB,EditorDraft.serializer())
            val rendered=renderEditedRepresentation(captured,before.worldBookPayload!!,before.worldBookPayload!!,
                WorldBook.serializer(),EntityItemOrigins(sourceB,mapOf("/entries" to listOf(0,1))))
            publishWithRawFields("edit_drafts",before.id,before,EditorDraft.serializer(),a,before,before,
                mapOf("worldBookPayload" to rendered),fieldSources=mapOf("worldBookPayload" to sourceA),
                containerSource=sourceA.copy(payloadField=null))
        }}.exceptionOrNull()
        assertNotNull(error);assertArrayEquals(bytes,a.readBytes())
    }
    @Test fun anExplicitlyDeclaredCopyFromAnotherDraftIsAllowedAndRetainsItsOwner():Unit=runBlocking {
        val f=Fixture();val b=f.draft("other-draft");val source=f.source(b);val bytes=b.readBytes()
        f.storage.withEntityRepresentations(setOf("edit_drafts")) {
            val payload=read("edit_drafts",source.id,EditorDraft.serializer())!!.worldBookPayload!!
            val raw=captureEditField(source,EditorDraft.serializer())
            val rendered=renderEditedRepresentation(raw,payload,payload,WorldBook.serializer(),
                EntityItemOrigins(source,mapOf("/entries" to listOf(0,1))))
            val planned=f.plannedDraft(payload)
            publishWithRawFields("edit_drafts",planned.id,planned,EditorDraft.serializer(),null,null,planned,
                mapOf("worldBookPayload" to rendered),fieldSources=mapOf("worldBookPayload" to source))
        }
        assertEquals(listOf("left","right"),f.owners(f.payload(f.file("edit_drafts","world_book_w"))))
        assertArrayEquals(bytes,b.readBytes())
    }
    @Test fun renderingDoesNotAuthorizeASourceWhoseUnknownOnlyVersionChanged():Unit=runBlocking {
        val f=Fixture();val original=f.book();val source=WorldBookRepository(f.storage).getForEdit("w")!!
        val target=f.file("edit_drafts","world_book_w")
        val error=runCatching{f.storage.withEntityRepresentations(setOf("world_books","edit_drafts")) {
            val rendered=renderEditedRepresentation(sourceFile(source.source),source.value,source.value,
                WorldBook.serializer(),EntityItemOrigins(source.source,mapOf("/entries" to listOf(0,1))))
            original.writeText(original.readText().replace("\"left\"","\"newer-owner\""))
            val planned=f.plannedDraft(source.value)
            publishWithRawFields("edit_drafts",planned.id,planned,EditorDraft.serializer(),null,null,planned,
                mapOf("worldBookPayload" to rendered),fieldSources=mapOf("worldBookPayload" to source.source))
        }}.exceptionOrNull()
        assertNotNull(error);assertFalse(target.exists());assertTrue(original.readText().contains("newer-owner"))
    }
    @Test fun renderedBytesCannotBeChangedAfterTheSourceProofWasRegistered():Unit=runBlocking {
        val f=Fixture();f.book();val source=WorldBookRepository(f.storage).getForEdit("w")!!
        val error=runCatching{f.storage.withEntityRepresentations(setOf("world_books","edit_drafts")) {
            val rendered=renderEditedRepresentation(sourceFile(source.source),source.value,source.value,
                WorldBook.serializer(),EntityItemOrigins(source.source,mapOf("/entries" to listOf(0,1))))
            rendered.writeText(rendered.readText().replace("\"left\"","\"wrong-owner\""))
            val planned=f.plannedDraft(source.value)
            publishWithRawFields("edit_drafts",planned.id,planned,EditorDraft.serializer(),null,null,planned,
                mapOf("worldBookPayload" to rendered),fieldSources=mapOf("worldBookPayload" to source.source))
        }}.exceptionOrNull()
        assertNotNull(error);assertFalse(f.file("edit_drafts","world_book_w").exists())
    }
}
