package com.example.chatbar.data.repository

import android.content.ContextWrapper
import com.example.chatbar.data.local.*
import com.example.chatbar.data.local.entity.*
import com.example.chatbar.domain.draft.EditorDraftSnapshots
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EditorDraftRepresentationRepositoryTest {
    @get:Rule val temp=TemporaryFolder()
    private inner class Fixture {
        val root=temp.newFolder()
        val storage=JsonFileStorage(object:ContextWrapper(null){override fun getFilesDir()=root})
        val drafts=EditorDraftRepository(storage)
        val raw="""{"id":"w","name":"Before","createdAt":1,"updatedAt":1,"futureRoot":{"raw":2e+05},"entries":[{"id":"repeat","content":"First","futureEntry":{"owner":"left"}},{"id":"repeat","content":"Second","futureEntry":{"owner":"right"}}]}"""
        fun file(type:String,id:String)=File(root,"entities/$type/$id.json")
        fun book()=file("world_books","w").apply{parentFile!!.mkdirs();writeText(raw)}
        fun oldDraft()=file("edit_drafts","world_book_w").apply{
            parentFile!!.mkdirs();writeText("""{"id":"world_book_w","entityType":"WORLD_BOOK","mode":"EDIT","targetId":"w","draftSessionId":"synthetic","createdAt":1,"updatedAt":1,"futureWrapper":{"raw":7e+02},"worldBookPayload":$raw}""")
        }
    }
    @Test fun actualDraftPublicationCancellationKeepsDiskAndTheWarmDraftProjection():Unit=runBlocking {
        val f=Fixture();f.book();f.drafts.initialize()
        val source=WorldBookRepository(f.storage).getForEdit("w")!!
        val draft=f.drafts.worldBookDraft("w","synthetic",source.value.copy(name="After"),source.value,
            baseUnownedHash=source.unownedFingerprint)
        var observed=false
        val publishing=launch(start=CoroutineStart.LAZY){
            f.drafts.saveWorldBookRepresentation(draft,null,null,
                EntityItemOrigins(source.source,mapOf("/entries" to listOf(0,1))))
        }
        val observer=launch(Dispatchers.Unconfined){f.storage.observeAll("edit_drafts",EditorDraft.serializer()).collect{
            if(it.any{value->value.title=="After"}){observed=true;publishing.cancel()}
        }}
        try{publishing.start();withTimeout(15_000){publishing.join()}}finally{observer.cancelAndJoin()}
        assertTrue(observed);assertTrue(publishing.isCancelled)
        assertEquals("After",f.drafts.getAll().single().title)
        assertEquals("After",f.storage.loadEntity("edit_drafts",draft.id,EditorDraft.serializer(),true)!!.title)
        assertTrue(f.file("edit_drafts",draft.id).readText().contains("2e+05"))
    }
    @Test fun movingADeletedSourcesDraftKeepsItsWrapperAndDoesNotDeleteANewerPriorVersion():Unit=runBlocking {
        val f=Fixture();val old=f.oldDraft();val before=old.readBytes()
        val record=f.drafts.getForEdit("world_book_w")!!
        val snapshots=EditorDraftSnapshots().apply{current=record.value;rememberSource(record)}
        val planned=record.value.copy(id="ignored-input",targetId=null,mode=EditorDraftMode.CREATE,
            worldBookPayload=record.value.worldBookPayload!!.copy(name="New slot"))
        val saved=snapshots.saveWorldBook(f.drafts,planned,record.value,
            EntityItemOrigins(record.source.copy(payloadField="worldBookPayload"),mapOf("/entries" to listOf(0,1)))){}!!
        assertEquals("world_book_new",saved.value.id);assertArrayEquals(before,old.readBytes())
        val current=f.file("edit_drafts","world_book_new")
        assertTrue(current.readText().contains("7e+02"));assertTrue(current.readText().contains("2e+05"))
        old.writeText(old.readText().replace("7e+02","9e+02"));val newer=old.readBytes()
        snapshots.remove(f.drafts,null)
        assertFalse(current.exists());assertArrayEquals(newer,old.readBytes())
        assertEquals(listOf("world_book_w"),f.drafts.getAll().map{it.id})
    }
    @Test fun unknownOnlyChangesRefuseTheExactDraftRemovalWithoutTouchingItsBytes():Unit=runBlocking {
        val f=Fixture();val file=f.oldDraft();val record=f.drafts.getForEdit("world_book_w")!!
        file.writeText(file.readText().replace("7e+02","9e+02"));val bytes=file.readBytes()
        assertFalse(f.drafts.deleteRepresentationIfUnchanged(record.value,record.source))
        assertArrayEquals(bytes,file.readBytes());assertEquals(record.value.id,f.drafts.getAll().single().id)
    }
    @Test fun existingCharacterAndFormatDraftFactoriesStillSaveDeleteAndKeepTheirPayloads():Unit=runBlocking {
        val f=Fixture()
        val format=FormatCard.create("Format synthetic","Existing text")
        val formatSaved=f.drafts.saveIfUnchanged(f.drafts.formatDraft(null,"format",format,null),null)!!
        val card=CharacterCard.create("Character synthetic","Opening")
        val character=f.drafts.characterDraft(null,"character",card,null,emptyList(),emptyList(),emptyList())
        val characterSaved=f.drafts.saveIfUnchanged(character,null)!!
        assertEquals(setOf("Format synthetic","Character synthetic"),f.drafts.getAll().map{it.title}.toSet())
        assertEquals(format,f.drafts.getById(formatSaved.id)!!.formatPayload)
        assertEquals(card,f.drafts.getById(characterSaved.id)!!.characterPayload)
        assertFalse(f.file("edit_drafts",formatSaved.id).readText().contains("worldBookBaseUnownedHash"))
        assertTrue(f.drafts.deleteIfUnchanged(formatSaved))
        assertEquals(characterSaved.id,f.drafts.getAll().single().id)
    }
    @Test fun theBaseUnownedWitnessSurvivesOwnedIdAndTimestampRewrites():Unit=runBlocking {
        val f=Fixture();val original=f.book();val bytes=original.readBytes()
        val record=WorldBookRepository(f.storage).getForEdit("w")!!
        assertNotNull(record.unownedFingerprint)
        val remapped=record.value.copy(id="owned-copy",updatedAt=999)
        val copy=f.file("world_books","owned-copy")
        copy.outputStream().use{PreservedEntityJson.rewrite(original,it,record.value,remapped,WorldBook.serializer(),f.storage.json)}
        assertEquals(record.unownedFingerprint,PreservedEntityJson.unownedFingerprint(copy,WorldBook.serializer().descriptor,f.storage.json))
        assertArrayEquals(bytes,original.readBytes())
        val draft=f.drafts.worldBookDraft("w","synthetic",record.value,record.value,baseUnownedHash=record.unownedFingerprint)
        val encoded=f.storage.json.encodeToString(EditorDraft.serializer(),draft.copy(targetId="owned-copy",worldBookPayload=remapped))
        assertEquals(record.unownedFingerprint,f.storage.json.decodeFromString(EditorDraft.serializer(),encoded).worldBookBaseUnownedHash)
    }
}
