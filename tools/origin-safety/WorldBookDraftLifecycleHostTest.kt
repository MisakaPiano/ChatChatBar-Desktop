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
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.ConcurrentHashMap
import com.example.chatbar.data.local.JsonFileStorage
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
class WorldBookDraftLifecycleHostTest {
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
        // Isolate editor operations from the separately pending PR25 startup path.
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


    private fun storage():JsonFileStorage = app.worldBookRepository.javaClass.getDeclaredField("storage")
        .apply{isAccessible=true}.get(app.worldBookRepository) as JsonFileStorage
    @Suppress("UNCHECKED_CAST")
    private fun locks() = JsonFileStorage::class.java.getDeclaredField("entityMutexes").apply{isAccessible=true}
        .get(storage()) as ConcurrentHashMap<String,Mutex>

    @Test fun editsMadeWhileExplicitDraftSaveWaitsAreNotMarkedSavedOrExited() {
        seed();val vm=editor();vm.description="First snapshot";vm.scheduleDraftSave()
        val mutexes=locks();val real=mutexes.getValue("edit_drafts");val attempted=CompletableDeferred<Unit>()
        val parent=vm.viewModelScope.coroutineContext[Job]!!
        val beforeJobs=parent.children.toSet();var exited=false
        check(real.tryLock())
        mutexes["edit_drafts"]=object:Mutex by real {
            override suspend fun lock(owner:Any?){attempted.complete(Unit);real.lock(owner)}
        }
        var held=true
        try {
            vm.saveDraftAndExit{exited=true}
            drive{attempted.isCompleted}
            val manual=parent.children.first{it !in beforeJobs}
            vm.description="Late edit still on screen";vm.scheduleDraftSave()
            real.unlock();held=false
            drive{manual.isCompleted}
            val payload=json.parseToJsonElement(draftFile.readText()).jsonObject.getValue("worldBookPayload").jsonObject
            assertEquals("First snapshot",payload.getValue("description").jsonPrimitive.content)
            assertFalse("A newer unsaved edit must keep the editor open",exited)
            assertTrue("The newer edit must remain marked unsaved",vm.hasUnsavedDraftChanges)
            assertEquals("Late edit still on screen",vm.description)
        } finally {if(held)real.unlock();mutexes["edit_drafts"]=real}
    }
    @Test fun editsMadeWhileFormalSaveWaitsKeepTheEditorOpenAndBecomeANewDraft() {
        seed();val vm=editor();runBlocking{app.worldBookRepository.getAll()}
        vm.description="First snapshot";vm.scheduleDraftSave()
        val mutexes=locks();val real=mutexes.getValue("world_books");val attempted=CompletableDeferred<Unit>()
        var held=false;var savedAndExited=false
        mutexes["world_books"]=object:Mutex by real {
            override suspend fun lock(owner:Any?) {
                val frames=Thread.currentThread().stackTrace.map{it.className+"."+it.methodName}
                if(!attempted.isCompleted && frames.any{it.contains("saveEntityPreservingRepresentation")||it.contains("saveFromEditorRepresentation")}){
                    check(real.tryLock());held=true;attempted.complete(Unit)
                }
                real.lock(owner)
            }
        }
        try {
            vm.save(onSuccess={savedAndExited=true})
            drive{attempted.isCompleted}
            vm.description="Late edit still on screen";vm.scheduleDraftSave()
            real.unlock();held=false
            drive{!vm.isSaving.value}
            val persisted=json.parseToJsonElement(bookFile.readText()).jsonObject
            assertEquals("First snapshot",persisted.getValue("description").jsonPrimitive.content)
            assertNotNull(persisted["futureRoot"])
            assertFalse("Newer changes must not be discarded by a stale success callback",savedAndExited)
            assertTrue(vm.hasLocalChanges)
            assertTrue(vm.hasUnsavedDraftChanges)
            assertEquals("Late edit still on screen",vm.description)
        } finally {if(held)real.unlock();mutexes["world_books"]=real}
    }
    @Test fun rowEditsDuringDraftPublicationKeepTheirActualOwnerOnTheFollowingDraftSave() {
        seed();val original=bookFile.readBytes();val vm=editor();vm.name="First draft snapshot";vm.scheduleDraftSave()
        val mutexes=locks();val real=mutexes.getValue("edit_drafts");val attempted=CompletableDeferred<Unit>()
        val parent=vm.viewModelScope.coroutineContext[Job]!!;val beforeJobs=parent.children.toSet()
        check(real.tryLock());var held=true;var exited=false
        mutexes["edit_drafts"]=object:Mutex by real {
            override suspend fun lock(owner:Any?){attempted.complete(Unit);real.lock(owner)}
        }
        try {
            vm.saveDraftAndExit{exited=true};drive{attempted.isCompleted}
            val manual=parent.children.first{it !in beforeJobs}
            vm.updateEntry(0,vm.entries[0].copy(content="Second"));vm.deleteEntry(1)
            real.unlock();held=false;drive{manual.isCompleted}
            assertFalse(exited);assertTrue(vm.hasUnsavedDraftChanges)
            mutexes["edit_drafts"]=real
            var complete=false;vm.saveDraftAndExit{complete=true};drive{complete||vm.draftError!=null}
            assertTrue("The newer raw draft must save: ${vm.draftError}",complete)
            val saved=json.parseToJsonElement(draftFile.readText()).jsonObject.getValue("worldBookPayload").jsonObject
            assertEquals("left",owner(saved));assertNotNull(saved["futureRoot"])
            assertEquals("Second",saved.getValue("entries").jsonArray.single().jsonObject.getValue("content").jsonPrimitive.content)
            assertArrayEquals(original,bookFile.readBytes())
        } finally {if(held)real.unlock();mutexes["edit_drafts"]=real}
    }
}
