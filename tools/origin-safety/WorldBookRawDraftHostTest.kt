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
class WorldBookRawDraftHostTest {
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
    @Test fun actualDraftRetainsRootAndCorrectEditedRowWithoutChangingTheOriginalBook() {
        seed();val before=bookFile.readBytes();val vm=editor()
        vm.updateEntry(0,vm.entries[0].copy(content="Second"));vm.deleteEntry(1)
        draft(vm)
        assertArrayEquals(before,bookFile.readBytes())
        assertNotNull(payload()["futureRoot"]);assertEquals(listOf("left"),owners(payload()))
        assertEquals("Second",payload().getValue("entries").jsonArray.single().jsonObject.getValue("content").jsonPrimitive.content)
        val root=json.parseToJsonElement(draftFile.readText()).jsonObject
        assertTrue(root.getValue("worldBookBaseUnownedHash").jsonPrimitive.content.length==64)
    }
    @Test fun updatingAnActuallyRestoredDraftKeepsItsOpaqueWrapperAndCanSaveAsANewBook() {
        seed();retainedLegacyDraft();val before=bookFile.readBytes();val vm=editor()
        assertNotNull(vm.restoreDraft);vm.restoreDraft()
        vm.updateEntry(0,vm.entries[0].copy(content="Second"));vm.deleteEntry(1);draft(vm)
        assertTrue(draftFile.readText().contains("7e+02"));assertNotNull(json.parseToJsonElement(draftFile.readText()).jsonObject["futureWrapper"])
        assertEquals(listOf("left"),owners(payload()));assertArrayEquals(before,bookFile.readBytes())
        vm.name="Legacy draft copy";save(vm,asNew=true)
        val created=json.parseToJsonElement(find("Legacy draft copy").readText()).jsonObject
        assertEquals(listOf("left"),owners(created));assertNotNull(created["futureRoot"])
        assertArrayEquals(before,bookFile.readBytes())
    }
    @Test fun aColdRetainedDraftSavesAsNewAfterItsSourceWasDeleted() {
        retainedLegacyDraft();assertFalse(bookFile.exists());val vm=editor();assertTrue(vm.sourceDeleted)
        vm.name="Cold retained copy";save(vm,asNew=true)
        val created=json.parseToJsonElement(find("Cold retained copy").readText()).jsonObject
        assertNotEquals("w",created.getValue("id").jsonPrimitive.content)
        assertEquals(listOf("left","right"),owners(created));assertNotNull(created["futureRoot"])
    }
    @Test fun actualDraftReopenAndTwoFormalSavesKeepTheSameSurvivingOwner() {
        seed();val first=editor();first.updateEntry(0,first.entries[0].copy(content="Second"));first.deleteEntry(1);draft(first)
        first.viewModelScope.cancel();val reopened=editor();assertNotNull(reopened.restoreDraft);reopened.restoreDraft()
        save(reopened)
        var book=json.parseToJsonElement(bookFile.readText()).jsonObject
        assertEquals(listOf("left"),owners(book));assertFalse(draftFile.exists())
        reopened.updateEntry(0,reopened.entries[0].copy(content="Third"));save(reopened)
        book=json.parseToJsonElement(bookFile.readText()).jsonObject
        assertEquals(listOf("left"),owners(book));assertNotNull(book["futureRoot"])
        assertEquals("Third",book.getValue("entries").jsonArray.single().jsonObject.getValue("content").jsonPrimitive.content)
    }
    @Test fun anUnknownOnlyNewerDraftCannotBeOverwrittenByItsOldOpenEditor() {
        seed();retainedLegacyDraft();val vm=editor();vm.restoreDraft()
        draftFile.writeText(draftFile.readText().replace("7e+02","9e+02"));val newer=draftFile.readBytes();val before=bookFile.readBytes()
        vm.description="Older editor change";vm.scheduleDraftSave();var exited=false
        vm.saveDraftAndExit{exited=true};drive{exited||vm.draftError!=null}
        assertFalse(exited);assertNotNull(vm.draftError)
        assertArrayEquals(newer,draftFile.readBytes());assertArrayEquals(before,bookFile.readBytes())
    }
    @Test fun aBrandNewBookStillSavesReopensItsDraftAndPublishesNormally() {
        val vm=WorldBookEditViewModel(null,"brand-new-synthetic").also{models.add(it);drive{it.draftReady}}
        vm.name="Brand new";vm.addEntry(WorldBookEntry.create(keys=listOf("synthetic"),content="Known text"));draft(vm)
        val newDraft=File(app.filesDir,"entities/edit_drafts/world_book_new.json")
        assertEquals("Brand new",payload(newDraft).getValue("name").jsonPrimitive.content)
        vm.name="Brand new revised";draft(vm)
        assertEquals("Brand new revised",payload(newDraft).getValue("name").jsonPrimitive.content)
        save(vm)
        val final=json.parseToJsonElement(find("Brand new revised").readText()).jsonObject
        assertEquals("Known text",final.getValue("entries").jsonArray.single().jsonObject.getValue("content").jsonPrimitive.content)
        assertFalse(newDraft.exists())
    }
    @Test fun newerUnknownBookDataIsKeptAndTheDraftCanStillBeSavedAsAnIndependentCopy() {
        seed();val first=editor();first.name="My retained draft";draft(first);first.viewModelScope.cancel()
        bookFile.writeText(bookFile.readText().replace("2e+05","3e+05"));val newer=bookFile.readBytes()
        val vm=editor();vm.restoreDraft();val draftBefore=draftFile.readBytes();var success=false
        vm.save(onSuccess={success=true},forceOverwrite=true);drive{!vm.isSaving.value}
        assertFalse(success);assertNotNull(vm.draftError)
        assertArrayEquals(newer,bookFile.readBytes());assertArrayEquals(draftBefore,draftFile.readBytes())
        save(vm,asNew=true)
        assertArrayEquals(newer,bookFile.readBytes())
        val copy=find("My retained draft");assertTrue(copy.readText().contains("2e+05"));assertEquals(listOf("left","right"),owners(json.parseToJsonElement(copy.readText()).jsonObject))
    }
    @Test fun explicitKnownFieldOverwriteStillWorksWhenTheUnownedBaseIsUnchanged() {
        seed();val first=editor();first.name="Chosen draft name";draft(first);first.viewModelScope.cancel()
        bookFile.writeText(bookFile.readText().replace("Synthetic book","Newer known name"))
        val vm=editor();assertTrue(vm.restoreConflict);vm.restoreDraft()
        var success=false;vm.save(onSuccess={success=true},forceOverwrite=true)
        drive{success||(!vm.isSaving.value&&vm.draftError!=null)};assertTrue("Explicit known overwrite must remain supported: ${vm.draftError}",success)
        val book=json.parseToJsonElement(bookFile.readText()).jsonObject
        assertEquals("Chosen draft name",book.getValue("name").jsonPrimitive.content)
        assertEquals(listOf("left","right"),owners(book));assertNotNull(book["futureRoot"])
    }
    @Test fun savingACopyThenEditingAgainTargetsTheNewCopyAndKeepsTheOriginalBytes() {
        seed();val before=bookFile.readBytes();val vm=editor();vm.name="New copy";save(vm,asNew=true)
        val copy=find("New copy");assertArrayEquals(before,bookFile.readBytes())
        vm.description="Second change to copy";vm.scheduleDraftSave();save(vm)
        assertArrayEquals(before,bookFile.readBytes())
        val data=json.parseToJsonElement(copy.readText()).jsonObject
        assertEquals("Second change to copy",data.getValue("description").jsonPrimitive.content)
        assertEquals(listOf("left","right"),owners(data));assertNotNull(data["futureRoot"])
    }
}
