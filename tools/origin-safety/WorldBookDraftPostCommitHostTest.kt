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
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.ConcurrentHashMap
import com.example.chatbar.data.local.JsonFileStorage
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
class WorldBookDraftPostCommitHostTest {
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
    @Test fun rawTargetConflictMustExposeTheExistingSaveAsNewDialog() {
        seed();val first=editor();first.name="My retained draft";draft(first);first.viewModelScope.cancel()
        bookFile.writeText(bookFile.readText().replace("2e+05","3e+05"));val newer=bookFile.readBytes()
        val vm=editor();vm.restoreDraft();val draftBefore=draftFile.readBytes();var success=false
        vm.save(onSuccess={success=true},forceOverwrite=true);drive{!vm.isSaving.value}
        assertFalse(success);assertNotNull(vm.draftError)
        assertArrayEquals(newer,bookFile.readBytes());assertArrayEquals(draftBefore,draftFile.readBytes())
        assertTrue("The real screen only offers Save As New when saveConflict is set",vm.saveConflict)
        vm.saveConflict=false;save(vm,asNew=true)
        assertArrayEquals(newer,bookFile.readBytes())
        assertTrue(find("My retained draft").readText().contains("2e+05"))
    }
    @Test fun editingDuringActualDraftCleanupKeepsTheRealBackGuardAndNewDraftDirty() {
        seed();val vm=editor();vm.description="Existing saved draft";draft(vm)
        vm.description="Formal snapshot";vm.scheduleDraftSave()
        val storage=app.worldBookRepository.javaClass.getDeclaredField("storage").apply{isAccessible=true}
            .get(app.worldBookRepository) as JsonFileStorage
        @Suppress("UNCHECKED_CAST")
        val mutexes=JsonFileStorage::class.java.getDeclaredField("entityMutexes").apply{isAccessible=true}
            .get(storage) as ConcurrentHashMap<String,Mutex>
        val real=mutexes.getValue("edit_drafts");val cleanup=CompletableDeferred<Unit>()
        var held=false;var exited=false
        mutexes["edit_drafts"]=object:Mutex by real {
            override suspend fun lock(owner:Any?) {
                val frames=Thread.currentThread().stackTrace.map{it.className+"."+it.methodName}
                if(!cleanup.isCompleted && frames.any{it.contains("deleteRepresentationIfUnchanged")}) {
                    check(real.tryLock());held=true;cleanup.complete(Unit)
                }
                real.lock(owner)
            }
        }
        try {
            vm.save(onSuccess={exited=true});drive{cleanup.isCompleted}
            assertTrue(vm.isSaving.value);assertFalse(exited)
            assertEquals("Formal snapshot",json.parseToJsonElement(bookFile.readText()).jsonObject.getValue("description").jsonPrimitive.content)
            vm.description="New edit during cleanup";vm.scheduleDraftSave()
            assertEquals("New edit during cleanup",vm.description)
            assertTrue("The actual Back route must still see local changes while cleanup is suspended",vm.hasLocalChanges)
            assertTrue("The new edit must not appear saved before cleanup finishes",vm.hasUnsavedDraftChanges)
            real.unlock();held=false;mutexes["edit_drafts"]=real;drive{!vm.isSaving.value}
            assertFalse(exited);assertTrue(vm.hasLocalChanges);assertTrue(vm.hasUnsavedDraftChanges)
            draft(vm)
            assertEquals("New edit during cleanup",payload().getValue("description").jsonPrimitive.content)
            assertEquals(listOf("left","right"),owners(payload()))
            assertEquals("Formal snapshot",json.parseToJsonElement(bookFile.readText()).jsonObject.getValue("description").jsonPrimitive.content)
        } finally {if(held)real.unlock();mutexes["edit_drafts"]=real}
    }
    @Test fun modalOnlyEditsDuringCleanupRemainDirtyAfterTheSaveFinishesAndColdReopen() {
        seed();val vm=editor();vm.description="Existing saved draft";draft(vm)
        vm.description="Formal snapshot";vm.scheduleDraftSave()
        val storage=app.worldBookRepository.javaClass.getDeclaredField("storage").apply{isAccessible=true}
            .get(app.worldBookRepository) as JsonFileStorage
        @Suppress("UNCHECKED_CAST")
        val mutexes=JsonFileStorage::class.java.getDeclaredField("entityMutexes").apply{isAccessible=true}
            .get(storage) as ConcurrentHashMap<String,Mutex>
        val real=mutexes.getValue("edit_drafts");val cleanup=CompletableDeferred<Unit>()
        var held=false;var exited=false
        mutexes["edit_drafts"]=object:Mutex by real {
            override suspend fun lock(owner:Any?) {
                val frames=Thread.currentThread().stackTrace.map{it.className+"."+it.methodName}
                if(!cleanup.isCompleted && frames.any{it.contains("deleteRepresentationIfUnchanged")}) {
                    check(real.tryLock());held=true;cleanup.complete(Unit)
                }
                real.lock(owner)
            }
        }
        try {
            vm.save(onSuccess={exited=true});drive{cleanup.isCompleted}
            assertTrue(vm.isSaving.value);assertFalse(exited)
            assertEquals("Formal snapshot",json.parseToJsonElement(bookFile.readText()).jsonObject.getValue("description").jsonPrimitive.content)
            vm.openEntryDialog(0);vm.updateEntryDialog(vm.entryModalState!!.copy(content="Pending modal text"))
            assertEquals("Pending modal text",vm.entryModalState!!.content)
            assertTrue("The actual Back route must still see local changes while cleanup is suspended",vm.hasLocalChanges)
            assertTrue("The new edit must not appear saved before cleanup finishes",vm.hasUnsavedDraftChanges)
            real.unlock();held=false;mutexes["edit_drafts"]=real;drive{!vm.isSaving.value}
            assertFalse(exited);assertTrue("Pending modal input must survive the final dirty-state recalculation",vm.hasLocalChanges);assertTrue(vm.hasUnsavedDraftChanges)
            draft(vm)
            val stored=json.parseToJsonElement(draftFile.readText()).jsonObject.getValue("openModalState").jsonPrimitive.content
            assertEquals("Pending modal text",json.parseToJsonElement(stored).jsonObject.getValue("content").jsonPrimitive.content)
            vm.viewModelScope.cancel();val reopened=editor();assertNotNull(reopened.restoreDraft);reopened.restoreDraft()
            assertEquals("Pending modal text",reopened.entryModalState!!.content)
            assertEquals(listOf("left","right"),owners(payload()))
            assertEquals("Formal snapshot",json.parseToJsonElement(bookFile.readText()).jsonObject.getValue("description").jsonPrimitive.content)
        } finally {if(held)real.unlock();mutexes["edit_drafts"]=real}
    }
    @Test fun openingAndDismissingAnUntouchedModalDoesNotCreateAnEditOrDraft() {
        seed();val bytes=bookFile.readBytes();val vm=editor()
        vm.openEntryDialog(0);vm.dismissEntryDialog()
        assertFalse(vm.hasLocalChanges);assertFalse(vm.hasUnsavedDraftChanges)
        var done=false;vm.saveDraftAndExit{done=true};drive{done}
        assertFalse(draftFile.exists());assertArrayEquals(bytes,bookFile.readBytes())
    }
    @Test fun cancellingOnlyTheEditedModalAfterDraftSaveDoesNotRestoreItsDiscardedInput() {
        seed();val bytes=bookFile.readBytes();val vm=editor()
        vm.openEntryDialog(0);vm.updateEntryDialog(vm.entryModalState!!.copy(content="Cancelled modal input"))
        draft(vm);assertTrue(draftFile.exists())
        vm.dismissEntryDialog();draft(vm)
        val saved=json.parseToJsonElement(draftFile.readText()).jsonObject
        assertTrue(saved["openModalState"]==null || saved["openModalState"] is JsonNull)
        assertArrayEquals(bytes,bookFile.readBytes());assertEquals(listOf("left","right"),owners(payload()))
        vm.viewModelScope.cancel();val reopened=editor()
        reopened.restoreDraft?.let { reopened.restoreDraft() }
        assertNull(reopened.entryModalState)
    }
    @Test fun savingANormalizedUnchangedEntryAlsoClearsItsPersistedModal() {
        seed();val bytes=bookFile.readBytes();val vm=editor();val original=vm.entries[0]
        vm.openEntryDialog(0);vm.updateEntryDialog(vm.entryModalState!!.copy(keys=" , "))
        draft(vm);assertTrue(draftFile.exists())
        assertNotNull(json.parseToJsonElement(draftFile.readText()).jsonObject["openModalState"])
        vm.saveEntryDialog();assertNull(vm.entryModalState)
        assertEquals("Normalization must leave the modeled entry unchanged",original,vm.entries[0])
        draft(vm)
        val saved=json.parseToJsonElement(draftFile.readText()).jsonObject
        assertTrue("Saving a dialog must clear its persisted UI state even when materialization changes no DTO",saved["openModalState"]==null || saved["openModalState"] is JsonNull)
        assertArrayEquals(bytes,bookFile.readBytes());assertEquals(listOf("left","right"),owners(payload()))
        vm.viewModelScope.cancel();val reopened=editor();reopened.restoreDraft?.let { reopened.restoreDraft() }
        assertNull(reopened.entryModalState)
    }
    @Test fun revertingPendingModalTextToItsOriginalValueUpdatesTheAlreadySavedDraft() {
        seed();val bytes=bookFile.readBytes();val vm=editor()
        vm.openEntryDialog(0);vm.updateEntryDialog(vm.entryModalState!!.copy(content="Temporary pending text"))
        draft(vm)
        val first=json.parseToJsonElement(draftFile.readText()).jsonObject.getValue("openModalState").jsonPrimitive.content
        assertEquals("Temporary pending text",json.parseToJsonElement(first).jsonObject.getValue("content").jsonPrimitive.content)
        vm.updateEntryDialog(vm.entryModalState!!.copy(content="First"))
        assertEquals("First",vm.entries[0].content);draft(vm)
        val saved=json.parseToJsonElement(draftFile.readText()).jsonObject.getValue("openModalState").jsonPrimitive.content
        assertEquals("Reverted UI input must replace the older pending text in the actual draft","First",json.parseToJsonElement(saved).jsonObject.getValue("content").jsonPrimitive.content)
        assertArrayEquals(bytes,bookFile.readBytes());assertEquals(listOf("left","right"),owners(payload()))
        vm.viewModelScope.cancel();val reopened=editor();reopened.restoreDraft?.let { reopened.restoreDraft() }
        assertEquals("First",reopened.entryModalState!!.content)
    }
    @Test fun revertingTheBookBodyUpdatesTheActualDraftWithoutChangingTheFormalBook() {
        seed();val bytes=bookFile.readBytes();val vm=editor()
        vm.description="Temporary body";draft(vm)
        vm.description="";draft(vm)
        assertEquals("",payload().getValue("description").jsonPrimitive.content)
        assertArrayEquals(bytes,bookFile.readBytes());assertEquals(listOf("left","right"),owners(payload()))
        vm.viewModelScope.cancel();val reopened=editor();reopened.restoreDraft?.let { reopened.restoreDraft() }
        assertEquals("",reopened.description)
    }
    @Test fun closingDuringTheFirstActualDraftPublicationFlushesTheLatestUiState() {
        seed();val bytes=bookFile.readBytes();val vm=editor()
        vm.openEntryDialog(0);vm.updateEntryDialog(vm.entryModalState!!.copy(content="Discarded pending text"))
        val storage=app.worldBookRepository.javaClass.getDeclaredField("storage").apply{isAccessible=true}.get(app.worldBookRepository) as JsonFileStorage
        @Suppress("UNCHECKED_CAST")
        val mutexes=JsonFileStorage::class.java.getDeclaredField("entityMutexes").apply{isAccessible=true}.get(storage) as ConcurrentHashMap<String,Mutex>
        val real=mutexes.getValue("edit_drafts");val queued=CompletableDeferred<Unit>();check(real.tryLock());var held=true
        val parent=vm.viewModelScope.coroutineContext[Job]!!;val previous=parent.children.toSet()
        mutexes["edit_drafts"]=object:Mutex by real{override suspend fun lock(owner:Any?){queued.complete(Unit);real.lock(owner)}}
        try{
            var exited=false;vm.saveDraftAndExit{exited=true};drive{queued.isCompleted}
            val manual=parent.children.first{it !in previous}
            vm.dismissEntryDialog();real.unlock();held=false;mutexes["edit_drafts"]=real
            drive{manual.isCompleted};assertFalse(exited)
            // Exercise the actual debounce, not another manual Save that could mask a lost reschedule.
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(700))
            drive{draftFile.exists()&&json.parseToJsonElement(draftFile.readText()).jsonObject["openModalState"].let{it==null||it is JsonNull}}
            assertArrayEquals(bytes,bookFile.readBytes());assertEquals(listOf("left","right"),owners(payload()))
            vm.viewModelScope.cancel();val reopened=editor();reopened.restoreDraft?.let{reopened.restoreDraft()};assertNull(reopened.entryModalState)
        }finally{if(held)real.unlock();mutexes["edit_drafts"]=real}
    }
    @Test fun cancelledOldRequestAfterRealPublicationRequeuesOnlyTheLatestFullSnapshot() {
        seed();val bytes=bookFile.readBytes();val vm=editor()
        val storage=app.worldBookRepository.javaClass.getDeclaredField("storage").apply{isAccessible=true}.get(app.worldBookRepository) as JsonFileStorage
        val publications=java.util.concurrent.CopyOnWriteArrayList<String>()
        val failures=java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val first=java.util.concurrent.atomic.AtomicBoolean(true)
        val observer=CoroutineScope(Dispatchers.Unconfined+Job()).launch {
            storage.observeAll("edit_drafts",com.example.chatbar.data.local.entity.EditorDraft.serializer()).collect { values ->
                val saved=values.firstOrNull{it.id=="world_book_w"} ?: return@collect
                val rawModal=saved.openModalState ?: return@collect
                val text=json.parseToJsonElement(rawModal).jsonObject.getValue("content").jsonPrimitive.content
                publications.add(text)
                if(first.compareAndSet(true,false)) try {
                    assertEquals("First published pending text",text)
                    assertTrue(draftFile.exists())
                    runBlocking(Dispatchers.Main.immediate) {
                        assertNull("Actual storage notification must precede VM receipt confirmation",vm.draftSavedAt)
                        vm.updateEntryDialog(vm.entryModalState!!.copy(content="First"))
                    }
                } catch(error:Throwable) {failures.add(error)}
            }
        }
        try {
            vm.openEntryDialog(0);vm.updateEntryDialog(vm.entryModalState!!.copy(content="First published pending text"))
            val oldRequest=WorldBookEditViewModel::class.java.getDeclaredField("draftJob").apply{isAccessible=true}.get(vm) as Job
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(700))
            drive{publications.isNotEmpty()||failures.isNotEmpty()}
            drive{oldRequest.isCompleted||failures.isNotEmpty()}
            assertTrue("Publication callback precondition failed: ${failures.firstOrNull()}",failures.isEmpty())
            assertTrue("Latest edit must cancel the actual old debounce Job",oldRequest.isCancelled)
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(700))
            drive{publications.size>=2||failures.isNotEmpty()}
            drive{!vm.hasUnsavedDraftChanges||failures.isNotEmpty()}
            assertTrue("Publication callback failed: ${failures.firstOrNull()}",failures.isEmpty())
            assertEquals(listOf("First published pending text","First"),publications.toList())
            val stored=json.parseToJsonElement(draftFile.readText()).jsonObject.getValue("openModalState").jsonPrimitive.content
            assertEquals("First",json.parseToJsonElement(stored).jsonObject.getValue("content").jsonPrimitive.content)
            assertArrayEquals(bytes,bookFile.readBytes());assertEquals(listOf("left","right"),owners(payload()))
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1500))
            assertEquals("The requeue must converge rather than publish in a busy loop",2,publications.size)
            vm.viewModelScope.cancel();val reopened=editor();reopened.restoreDraft?.let{reopened.restoreDraft()}
            assertEquals("First",reopened.entryModalState!!.content)
        }finally{observer.cancel();runBlocking{observer.join()}}
    }
    @Test fun disposingTheVmAtRealPublicationDoesNotRestartAWriterOrDiscardItsCommit() {
        seed();val bytes=bookFile.readBytes();val vm=editor()
        val storage=app.worldBookRepository.javaClass.getDeclaredField("storage").apply{isAccessible=true}.get(app.worldBookRepository) as JsonFileStorage
        val publications=java.util.concurrent.CopyOnWriteArrayList<String>();val failures=java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val first=java.util.concurrent.atomic.AtomicBoolean(true);val scope=CoroutineScope(Dispatchers.Unconfined+Job())
        val parent=vm.viewModelScope.coroutineContext[Job]!!
        val observer=scope.launch {
            storage.observeAll("edit_drafts",com.example.chatbar.data.local.entity.EditorDraft.serializer()).collect { values ->
                val saved=values.firstOrNull{it.id=="world_book_w"} ?: return@collect
                val rawModal=saved.openModalState ?: return@collect
                publications.add(json.parseToJsonElement(rawModal).jsonObject.getValue("content").jsonPrimitive.content)
                if(first.compareAndSet(true,false)) try {
                    assertTrue(draftFile.exists())
                    runBlocking(Dispatchers.Main.immediate) {
                        assertNull(vm.draftSavedAt)
                        vm.updateEntryDialog(vm.entryModalState!!.copy(content="First"))
                        vm.viewModelScope.cancel()
                    }
                }catch(error:Throwable){failures.add(error)}
            }
        }
        try {
            vm.openEntryDialog(0);vm.updateEntryDialog(vm.entryModalState!!.copy(content="Committed before VM disposal"))
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(700))
            drive{parent.isCompleted||failures.isNotEmpty()}
            assertTrue("Dispose callback precondition failed: ${failures.firstOrNull()}",failures.isEmpty());assertTrue(parent.isCancelled)
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(2000))
            assertEquals(listOf("Committed before VM disposal"),publications.toList());assertTrue(parent.children.none())
            val disk=json.parseToJsonElement(draftFile.readText()).jsonObject.getValue("openModalState").jsonPrimitive.content
            assertEquals("Committed before VM disposal",json.parseToJsonElement(disk).jsonObject.getValue("content").jsonPrimitive.content)
            val warm=runBlocking{app.editorDraftRepository.getAll().single()}
            assertEquals(disk,warm.openModalState);assertArrayEquals(bytes,bookFile.readBytes())
            assertEquals(listOf("left","right"),owners(payload()))
            val reopened=editor();reopened.restoreDraft?.let{reopened.restoreDraft()}
            assertEquals("Committed before VM disposal",reopened.entryModalState!!.content)
        }finally{scope.cancel();runBlocking{observer.join()}}
    }
}
