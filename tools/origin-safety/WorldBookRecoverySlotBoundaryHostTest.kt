package com.example.chatbar.data.repository

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import androidx.lifecycle.viewModelScope
import com.example.chatbar.ChatBarApp
import com.example.chatbar.ui.worldbook.WorldBookEditViewModel
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import com.example.chatbar.data.local.entity.WorldBookEntry
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlinx.serialization.json.*

/** Actual editor VM methods used by Save/Draft/entry controls; host only,
 * without a fake writer, paid API or reconstructed player input. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],application=Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class WorldBookRecoverySlotBoundaryHostTest {
    private lateinit var app: ChatBarApp
    private val models=mutableListOf<WorldBookEditViewModel>()
    private val json=Json{ignoreUnknownKeys=true}
    private val raw="""{"id":"w","name":"Synthetic book","createdAt":1,"updatedAt":1,"futureRoot":{"raw":2e+05},"entries":[{"id":"repeat","content":"First","futureEntry":{"owner":"left"}},{"id":"repeat","content":"Second","futureEntry":{"owner":"right"}}]}"""
    private val bookFile get()=File(app.filesDir,"entities/world_books/w.json")
    private val draftFile get()=File(app.filesDir,"entities/edit_drafts/world_book_w.json")
    @Before fun setup() {
        val base=RuntimeEnvironment.getApplication()
        app=ChatBarApp()
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext",Context::class.java).apply{isAccessible=true}.invoke(app,base)
        ChatBarApp::class.java.getDeclaredField("instance").apply{isAccessible=true}.set(null,app)
        // Same established host-bootstrap boundary: real dependency constructors,
        // no onCreate/community/bootstrap or generation action.
        // Real editor/repositories, explicitly excluding pending PR25 bootstrap.
        app.applicationScope.cancel()
        ChatBarApp::class.java.getDeclaredMethod("initializeDependencies").apply{isAccessible=true}.invoke(app)
    }
    @After fun stop() {
        models.forEach{it.viewModelScope.cancel()}
        drive { models.all { it.viewModelScope.coroutineContext[Job]?.isCompleted != false } }
        if(::app.isInitialized){app.applicationScope.cancel();runCatching{app.voicePlaybackController.stop()}}
    }
    private fun seed(text:String=raw){bookFile.parentFile!!.mkdirs();bookFile.writeText(text)}
    private fun drive(condition:()->Boolean) {
        val deadline=System.nanoTime()+20_000_000_000L
        while(!condition()&&System.nanoTime()<deadline){Shadows.shadowOf(Looper.getMainLooper()).idle();Thread.yield()}
        assertTrue("Actual editor did not reach the required state",condition())
    }
    private fun editor():WorldBookEditViewModel=WorldBookEditViewModel("w","synthetic-editor").also{
        models.add(it);drive{it.draftReady}
    }
    private fun save(vm:WorldBookEditViewModel,asNew:Boolean=false) {
        var success=false
        vm.save(onSuccess={success=true},saveAsNew=asNew)
        drive{success||(!vm.isSaving.value&&vm.draftError!=null)}
        assertTrue("Actual editor save must succeed; error=${vm.draftError}",success)
    }
    private fun owner(value:JsonObject)=value.getValue("entries").jsonArray.single().jsonObject
        .getValue("futureEntry").jsonObject.getValue("owner").jsonPrimitive.content


    private fun draft(vm:WorldBookEditViewModel) {
        vm.scheduleDraftSave();var done=false
        vm.saveDraftAndExit{done=true};drive{done||vm.draftError!=null}
        assertTrue("Actual raw draft save must complete: ${vm.draftError}",done)
    }
    private fun payload(file:File=draftFile)=json.parseToJsonElement(file.readText()).jsonObject.getValue("worldBookPayload").jsonObject
    private fun owners(book:JsonObject)=book.getValue("entries").jsonArray.map{
        it.jsonObject.getValue("futureEntry").jsonObject.getValue("owner").jsonPrimitive.content}
    private fun find(name:String)=File(app.filesDir,"entities/world_books").listFiles().orEmpty().single{
        it.extension=="json"&&json.parseToJsonElement(it.readText()).jsonObject["name"]?.jsonPrimitive?.content==name}
    private fun retainedLegacyDraft() {
        draftFile.parentFile!!.mkdirs()
        draftFile.writeText("""{"id":"world_book_w","entityType":"WORLD_BOOK","mode":"EDIT","targetId":"w","draftSessionId":"prior-synthetic","createdAt":1,"updatedAt":1,"futureWrapper":{"raw":7e+02},"worldBookPayload":$raw}""")
    }

    private fun snapshots(): List<File> = File(app.noBackupFilesDir, "editor-origins-v1")
        .listFiles().orEmpty().filter { it.name.startsWith("worldbook-v1-") && it.extension == "raw" }

    private fun origin(source: com.example.chatbar.data.local.EntityEditSource) =
        com.example.chatbar.data.local.EntityItemOrigins(source, mapOf("/entries" to listOf(0, 1)))

    private fun coldRepositories() {
        val storage = com.example.chatbar.data.local.JsonFileStorage(app)
        for ((name, value) in listOf("jsonFileStorage" to storage,
            "worldBookRepository" to WorldBookRepository(storage),
            "editorDraftRepository" to EditorDraftRepository(storage))) {
            ChatBarApp::class.java.getDeclaredField(name).apply { isAccessible = true }.set(app, value)
        }
    }

    private fun detachedDraft(): WorldBookEditViewModel {
        seed(); val first = editor(); first.name = "Detached original EDIT"; draft(first)
        runBlocking { app.worldBookRepository.delete("w") }
        first.viewModelScope.cancel(); drive { first.viewModelScope.coroutineContext[Job]!!.isCompleted }
        coldRepositories()
        return editor().also { assertTrue(it.sourceDeleted) }
    }

    @Test fun coldDetachedEditCanSaveAgainWithoutTakingOccupiedIndependentNewSlot() {
        val recovered = detachedDraft()
        val independent = WorldBookEditViewModel(null, "independent-create").also { models.add(it); drive { it.draftReady } }
        independent.name = "Independent CREATE to retain"; draft(independent)
        val newSlot = File(app.filesDir, "entities/edit_drafts/world_book_new.json")
        val independentBytes = newSlot.readBytes()
        recovered.description = "More edits after cold recovery"; draft(recovered)
        assertArrayEquals(independentBytes, newSlot.readBytes())
        assertTrue(draftFile.exists()); assertFalse(bookFile.exists())
        val actual = json.parseToJsonElement(draftFile.readText()).jsonObject
        assertEquals("world_book_w", actual.getValue("id").jsonPrimitive.content)
        assertEquals("w", actual.getValue("targetId").jsonPrimitive.content)
        assertEquals("EDIT", actual.getValue("mode").jsonPrimitive.content)
        assertEquals("More edits after cold recovery", payload().getValue("description").jsonPrimitive.content)
        assertTrue(draftFile.readText().contains("2e+05"))
    }

    @Test fun coldDetachedEditAutoSaveKeepsItsEditIdentityWhenNewSlotIsEmpty() {
        val recovered = detachedDraft()
        recovered.description = "Real auto-save after recovery"; recovered.scheduleDraftSave()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(700))
        drive { recovered.draftError != null || !recovered.hasUnsavedDraftChanges }
        assertNull(recovered.draftError)
        assertTrue("Recovered EDIT must stay in its original slot", draftFile.exists())
        assertFalse(File(app.filesDir, "entities/edit_drafts/world_book_new.json").exists())
        assertEquals("Real auto-save after recovery", payload().getValue("description").jsonPrimitive.content)
        assertTrue(draftFile.readText().contains("2e+05")); assertFalse(bookFile.exists())
    }

    @Test fun managementDiscardAlsoInvalidatesEditorThatChoseOriginalInsteadOfRestoringDraft() {
        seed(); val first = editor(); first.name = "Ignored old draft"; draft(first)
        first.viewModelScope.cancel(); drive { first.viewModelScope.coroutineContext[Job]!!.isCompleted }
        val retained = editor(); assertNotNull(retained.restoreDraft); retained.keepOriginal()
        retained.name = "Queued edit before management discard"; retained.scheduleDraftSave()
        runBlocking { app.editorDraftRepository.delete("world_book_w", requireSuccess = true) }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        drive { retained.draftReady }
        var done = false; retained.saveDraftAndExit { done = true }; drive { done || retained.draftError != null }
        assertTrue("The cleared editor should exit cleanly", done)
        assertFalse("A cleared ignored draft must not be recreated by the old editor", draftFile.exists())
        assertEquals("Synthetic book", retained.name); assertEquals(raw, bookFile.readText())
        retained.name = "Genuine new edit after clear"; draft(retained)
        assertEquals("Genuine new edit after clear", payload().getValue("name").jsonPrimitive.content)
        assertEquals(raw, bookFile.readText())
    }

    @Test fun foreignStorageCannotMintAnOriginalCapabilityBoundToThisOwnersRoot(): Unit = runBlocking {
        seed(); val owner = app.worldBookRepository.createEditSourceOwner()
        val otherRoot = File(app.cacheDir, "synthetic-foreign-source").apply { mkdirs() }
        val foreignFile = File(otherRoot, "entities/world_books/w.json").apply {
            parentFile!!.mkdirs(); writeText(raw.replace("2e+05", "8e+05"))
        }
        val foreignBytes = foreignFile.readBytes()
        val context = object : ContextWrapper(app) { override fun getFilesDir() = otherRoot }
        val foreign = WorldBookRepository(com.example.chatbar.data.local.JsonFileStorage(context))
        try {
            val failure = runCatching {
                val wronglyIssued = foreign.getForEdit("w", owner)!!
                app.worldBookRepository.saveFromEditorRepresentation(wronglyIssued.value.copy(id = "foreign-escaped-copy"),
                    origin(wronglyIssued.source), null, wronglyIssued.unownedFingerprint) { }
            }.exceptionOrNull()
            assertFalse("Foreign bytes must not be minted into a capability for this data root",
                File(bookFile.parentFile, "foreign-escaped-copy.json").exists())
            assertTrue(failure is java.io.IOException)
            assertArrayEquals(foreignBytes, foreignFile.readBytes()); assertEquals(raw, bookFile.readText())
        } finally { owner.close() }
    }
    @Test fun foreignOwnerCannotPublishACommittedNewBookBeforeRootRefusal(): Unit = runBlocking {
        seed(); val owner = app.worldBookRepository.createEditSourceOwner()
        val otherRoot = File(app.cacheDir, "synthetic-foreign-publication").apply { mkdirs() }
        val context = object : ContextWrapper(app) { override fun getFilesDir() = otherRoot }
        val foreign = WorldBookRepository(com.example.chatbar.data.local.JsonFileStorage(context))
        val fresh = com.example.chatbar.data.local.entity.WorldBook(id = "foreign-new", name = "Foreign new synthetic")
        try {
            val failure = runCatching { foreign.saveForEditor(fresh, retainedSourceOwner = owner) }.exceptionOrNull()
            assertFalse("Wrong-root owner must be refused before any foreign publication",
                File(otherRoot, "entities/world_books/foreign-new.json").exists())
            assertTrue(failure is java.io.IOException)
            assertEquals(raw, bookFile.readText())
            assertTrue(snapshots().isEmpty())
        } finally { owner.close() }
    }

    @Test fun managementDiscardIgnoredDraftAfterOriginalDeletionDoesNotResurrectSnapshot() {
        seed(); val first=editor(); first.name="Ignored recovery"; draft(first)
        first.viewModelScope.cancel(); drive{first.viewModelScope.coroutineContext[Job]!!.isCompleted}
        val retained=editor(); assertNotNull(retained.restoreDraft); retained.keepOriginal()
        retained.name="Queued before both deletions"; retained.scheduleDraftSave()
        runBlocking {
            app.worldBookRepository.delete("w")
            app.editorDraftRepository.delete("world_book_w",requireSuccess=true)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle();drive{retained.draftReady}
        var done=false;retained.saveDraftAndExit{done=true};drive{done||retained.draftError!=null}
        assertTrue(done);assertFalse(draftFile.exists());assertFalse(bookFile.exists())
        assertEquals("",retained.name)
        retained.name="New explicit work after discard";draft(retained)
        assertTrue(draftFile.exists());assertFalse(File(draftFile.parentFile,"world_book_new.json").exists())
        assertEquals("New explicit work after discard",payload().getValue("name").jsonPrimitive.content)
        assertFalse(bookFile.exists())
    }

    @Test fun ignoredDraftCompareAndSetStillPreservesANewerIndependentDraft(): Unit=runBlocking {
        seed();val first=editor();first.name="Old ignored content";draft(first)
        first.viewModelScope.cancel();drive{first.viewModelScope.coroutineContext[Job]!!.isCompleted}
        val retained=editor();val old=checkNotNull(retained.restoreDraft);retained.keepOriginal()
        val newer=old.copy(draftSessionId="new-independent-session",updatedAt=old.updatedAt+1000,
            worldBookPayload=checkNotNull(old.worldBookPayload).copy(name="New independent draft"))
        assertNotNull(app.editorDraftRepository.saveIfUnchanged(newer,old))
        val newerBytes=draftFile.readBytes()
        retained.name="Stale edit";retained.scheduleDraftSave()
        var done=false;retained.saveDraftAndExit{done=true};drive{done||retained.draftError!=null}
        assertFalse(done);assertNotNull(retained.draftError)
        assertArrayEquals(newerBytes,draftFile.readBytes());assertEquals(raw,bookFile.readText())
    }

    @Test fun foreignOwnerCannotPublishThroughLockedRepresentationPath(): Unit=runBlocking {
        seed();val owner=app.worldBookRepository.createEditSourceOwner()
        val otherRoot=File(app.cacheDir,"synthetic-foreign-locked").apply{mkdirs()}
        val foreignFile=File(otherRoot,"entities/world_books/w.json").apply{parentFile!!.mkdirs();writeText(raw.replace("2e+05","7e+05"))}
        val before=foreignFile.readBytes()
        val context=object:ContextWrapper(app){override fun getFilesDir()=otherRoot}
        val foreign=WorldBookRepository(com.example.chatbar.data.local.JsonFileStorage(context))
        try{
            val record=checkNotNull(foreign.getForEdit("w"))
            val failure=runCatching{foreign.saveFromEditorRepresentation(record.value.copy(id="foreign-locked-copy"),
                origin(record.source),null,record.unownedFingerprint,owner){}}.exceptionOrNull()
            assertTrue(failure is java.io.IOException)
            assertFalse(File(foreignFile.parentFile,"foreign-locked-copy.json").exists())
            assertEquals(listOf("w"),foreign.getAll().map{it.id})
            assertArrayEquals(before,foreignFile.readBytes());assertEquals(raw,bookFile.readText())
            assertTrue(snapshots().isEmpty())
        }finally{owner.close()}
    }

    @Test fun sameRootOwnersSupportOrdinaryAndLockedReceiptPublication(): Unit=runBlocking {
        seed();val owner=app.worldBookRepository.createEditSourceOwner()
        try{
            val first=checkNotNull(app.worldBookRepository.getForEdit("w",owner))
            val updated=app.worldBookRepository.saveFromEditorRepresentation(first.value.copy(name="Same-root locked update"),
                origin(first.source),first.source,first.unownedFingerprint,owner){}
            assertEquals("Same-root locked update",updated.value.name)
            assertTrue(bookFile.readText().contains("2e+05"));assertEquals(listOf("left","right"),owners(json.parseToJsonElement(bookFile.readText()).jsonObject))
            checkNotNull(updated.source.retained).pin(updated.source,app.filesDir).use{assertEquals(bookFile.readText(),it.file(updated.source,app.filesDir).readText())}
            val created=app.worldBookRepository.saveForEditor(com.example.chatbar.data.local.entity.WorldBook(id="opaque-logical-id",name="Same-root new"),retainedSourceOwner=owner)
            val createdFile=File(bookFile.parentFile,"opaque-logical-id.json")
            checkNotNull(created.source.retained).pin(created.source,app.filesDir).use{assertArrayEquals(createdFile.readBytes(),it.file(created.source,app.filesDir).readBytes())}
            assertEquals(setOf("w","opaque-logical-id"),app.worldBookRepository.getAll().map{it.id}.toSet())
        }finally{owner.close()}
        assertTrue(snapshots().isEmpty())
    }

}
