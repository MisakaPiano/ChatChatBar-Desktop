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
import java.util.concurrent.atomic.AtomicInteger
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.WorldBook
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
class WorldBookEditorBoundaryHostTest {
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
        seed();card() // Before repository constructors can initialize a cached list.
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


    private fun card():File=File(app.filesDir,"entities/character_cards/source-card.json").apply {
        parentFile!!.mkdirs()
        writeText("""{"id":"source-card","name":"Synthetic source","greeting":"Synthetic","editMode":"STRUCTURED","createdAt":1,"updatedAt":1,"futureRoot":{"raw":2e+05},"characters":[{"id":"left","name":"Left","profile":"Retained summary","appearance":"Imported appearance","futurePerson":{"owner":"left"}},{"id":"right","name":"Right","appearance":"Unselected appearance","futurePerson":{"owner":"right"}}]}""")
    }
    private fun imported():Pair<WorldBookEditViewModel,File> {
        seed();val card=card();val vm=editor()
        drive{vm.availableCharacterCards.value.any{it.id=="source-card"}}
        val result=vm.importCharacterCardCharacters("source-card",setOf("left"))
        assertNotNull(result)
        assertTrue(vm.entries.any{it.content.contains("Imported appearance")})
        return vm to card
    }
    private fun clear(vm:WorldBookEditViewModel):Result<Unit> {
        var result:Result<Unit>?=null
        vm.clearImportedCharacterSections("source-card",setOf("left")){result=it}
        drive{result!=null};return result!!
    }
    @Test fun textChangedAfterImportIsNotDeletedByTheLaterClearConfirmation() {
        val (vm,file)=imported()
        val old=runBlocking{app.characterRepository.getById("source-card")}!!
        runBlocking{app.characterRepository.update(old.copy(characters=old.characters.map{
            if(it.id=="left")it.copy(appearance="New text never imported")else it}))}
        val before=file.readBytes()
        val result=clear(vm)
        assertTrue("Changed imported source must refuse clearing",result.isFailure)
        assertArrayEquals(before,file.readBytes())
        assertTrue(file.readText().contains("New text never imported"))
        assertTrue(vm.entries.any{it.content.contains("Imported appearance")})
        assertFalse(vm.entries.any{it.content.contains("New text never imported")})
    }
    @Test fun unchangedImportedTextClearsButRetainsSummaryOtherPeopleAndOpaqueOwners() {
        val (vm,file)=imported();assertTrue(clear(vm).isSuccess)
        val result=json.parseToJsonElement(file.readText()).jsonObject
        val people=result.getValue("characters").jsonArray.map{it.jsonObject}
        assertEquals("",people[0]["appearance"]?.jsonPrimitive?.content.orEmpty())
        assertEquals("Retained summary",people[0].getValue("profile").jsonPrimitive.content)
        assertEquals("Unselected appearance",people[1].getValue("appearance").jsonPrimitive.content)
        assertEquals(listOf("left","right"),people.map{it.getValue("futurePerson").jsonObject.getValue("owner").jsonPrimitive.content})
        assertNotNull(result["futureRoot"])
    }
    @Test fun unrelatedSourceChangesDoNotPreventClearingTheActuallyImportedFields() {
        val (vm,file)=imported()
        val old=runBlocking{app.characterRepository.getById("source-card")}!!
        runBlocking{app.characterRepository.update(old.copy(characters=old.characters.map{
            if(it.id=="left")it.copy(profile="New retained summary",imagePrompt="New retained prompt")
            else it.copy(appearance="New unselected appearance")}))}
        assertTrue(clear(vm).isSuccess)
        val people=json.parseToJsonElement(file.readText()).jsonObject.getValue("characters").jsonArray.map{it.jsonObject}
        assertEquals("",people[0]["appearance"]?.jsonPrimitive?.content.orEmpty())
        assertEquals("New retained summary",people[0].getValue("profile").jsonPrimitive.content)
        assertEquals("New retained prompt",people[0].getValue("imagePrompt").jsonPrimitive.content)
        assertEquals("New unselected appearance",people[1].getValue("appearance").jsonPrimitive.content)
    }
    @Test fun cancelledActualEditorSaveWhileWaitingForTheWriteLockDoesNotPublish() {
        seed();val vm=editor();runBlocking{app.worldBookRepository.getAll()}
        val storageField=app.worldBookRepository.javaClass.getDeclaredField("storage").apply{isAccessible=true}
        val storage=storageField.get(app.worldBookRepository) as JsonFileStorage
        @Suppress("UNCHECKED_CAST")
        val locks=JsonFileStorage::class.java.getDeclaredField("entityMutexes").apply{isAccessible=true}.get(storage) as ConcurrentHashMap<String,Mutex>
        val real=locks.getValue("world_books");val attempts=AtomicInteger();val queued=CompletableDeferred<Unit>()
        var held=false
        var actualWriteFrames:List<String> = emptyList()
        // Observe the real storage mutation rather than assuming how many
        // unrelated reads will precede it. Hold its actual mutex before its
        // lock call; no writer, publication callback or Job is replaced.
        locks["world_books"]=object:Mutex by real {
            override suspend fun lock(owner:Any?) {
                attempts.incrementAndGet()
                val frames=Thread.currentThread().stackTrace.map{it.className+"."+it.methodName}
                if(!queued.isCompleted&&frames.any{it.contains("saveEntityPreservingRepresentation")||it.contains("saveFromEditorRepresentation")}) {
                    check(real.tryLock());held=true;actualWriteFrames=frames
                    queued.complete(Unit)
                }
                real.lock(owner)
            }
        }
        val before=bookFile.readBytes();var success=false
        try {
            vm.name="Should not publish";vm.save(onSuccess={success=true})
            drive{queued.isCompleted};assertTrue(held)
            assertTrue(actualWriteFrames.any{it.contains("saveEntityPreservingRepresentation")||it.contains("saveFromEditorRepresentation")})
            println("ACTUAL_WRITE_LOCK="+actualWriteFrames.joinToString(" | "))
            assertArrayEquals(before,bookFile.readBytes())
            vm.viewModelScope.cancel();real.unlock();held=false
            drive{!vm.isSaving.value}
            assertArrayEquals("Cancelled actual editor must not publish after the lock is released",before,bookFile.readBytes())
            assertFalse(success)
        } finally {if(held)real.unlock();locks["world_books"]=real}
    }
    @Test fun cancellationAtActualPublicationKeepsTheCommittedBookAndItsProjection() {
        seed();val vm=editor();runBlocking{app.worldBookRepository.getAll()}
        val storageField=app.worldBookRepository.javaClass.getDeclaredField("storage").apply{isAccessible=true}
        val storage=storageField.get(app.worldBookRepository) as JsonFileStorage
        var observed=false
        val observer=CoroutineScope(Dispatchers.Unconfined).launch {
            storage.observeAll("world_books",WorldBook.serializer()).collect { values ->
                if(values.any{it.id=="w"&&it.name=="Committed"}){observed=true;vm.viewModelScope.cancel()}
            }
        }
        try {
            vm.name="Committed";vm.save(onSuccess={})
            drive{observed&&!vm.isSaving.value}
            assertEquals("Committed",json.parseToJsonElement(bookFile.readText()).jsonObject.getValue("name").jsonPrimitive.content)
            assertEquals("Committed",runBlocking{app.worldBookRepository.getAll()}.first{it.id=="w"}.name)
            assertNotNull(json.parseToJsonElement(bookFile.readText()).jsonObject["futureRoot"])
        } finally {observer.cancel()}
    }
}
