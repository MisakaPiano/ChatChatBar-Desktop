package com.example.chatbar.data.repository

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.example.chatbar.ChatBarApp
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.ui.kit.ChatBarTheme
import com.example.chatbar.ui.worldbook.WorldBookEditScreen
import com.example.chatbar.ui.worldbook.WorldBookEditViewModel
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TestName
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/** Real Compose screen, VM and disk; controlled repository lock, synthetic only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],qualifiers="w411dp-h1100dp",application=Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WorldBookDraftScreenHostUiTest {
    @get:Rule val rule=createAndroidComposeRule<ComponentActivity>()
    @get:Rule val method=TestName()
    private lateinit var app:ChatBarApp
    private val models=mutableListOf<WorldBookEditViewModel>()
    private val json=Json{ignoreUnknownKeys=true}
    private val book get()=File(app.filesDir,"entities/world_books/w.json")
    private val draftFile get()=File(app.filesDir,"entities/edit_drafts/world_book_w.json")
    private val raw="""{"id":"w","name":"Synthetic book","createdAt":1,"updatedAt":1,"futureRoot":{"raw":2e+05},"entries":[{"id":"repeat","content":"First","futureEntry":{"owner":"left"}},{"id":"repeat","content":"Second","futureEntry":{"owner":"right"}}]}"""
    private val evidence get()=File(System.getProperty("user.dir"),"build/origin-safety-evidence").also{it.mkdirs()}
    private fun note(s:String){File(evidence,method.methodName+".events").appendText(s+"\n")}
    private fun tree(label:String){File(evidence,method.methodName+"-"+label+".txt").writeText(
        rule.onAllNodes(isRoot(),useUnmergedTree=true).fetchSemanticsNodes().mapIndexed{i,_->
            rule.onAllNodes(isRoot(),useUnmergedTree=true)[i].printToString()}.joinToString("\n"))}
    @Before fun setup(){
        val base=ApplicationProvider.getApplicationContext<Application>();app=ChatBarApp()
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext",Context::class.java).apply{isAccessible=true}.invoke(app,base)
        ChatBarApp::class.java.getDeclaredField("instance").apply{isAccessible=true}.set(null,app)
        app.applicationScope.cancel()
        rule.runOnUiThread{ChatBarApp::class.java.getDeclaredMethod("initializeDependencies").apply{isAccessible=true}.invoke(app)}
        book.parentFile!!.mkdirs();book.writeText(raw)
        note("real WorldBookEditScreen; synthetic data; SDK28 native-graphics host, not phone/emulator; no API")
    }
    @After fun stop(){models.forEach{it.viewModelScope.cancel()};if(::app.isInitialized){app.applicationScope.cancel();runCatching{app.voicePlaybackController.stop()}}}
    private fun await(condition:()->Boolean){rule.waitUntil(20_000){Shadows.shadowOf(Looper.getMainLooper()).idle();condition()}}
    private fun editor():WorldBookEditViewModel=rule.runOnUiThread{WorldBookEditViewModel("w","synthetic-screen").also{models.add(it)}}.also{vm->await{vm.draftReady}}
    private fun createDraft(vm:WorldBookEditViewModel){
        var done=false;rule.runOnUiThread{vm.scheduleDraftSave();vm.saveDraftAndExit{done=true}}
        await{done||vm.draftError!=null};assertTrue("Synthetic preparation must save actual raw draft: ${vm.draftError}",done)
    }
    private fun show(vm:WorldBookEditViewModel,onBack:()->Unit){rule.setContent{ChatBarTheme{WorldBookEditScreen("w",onBack=onBack,viewModel=vm)}};rule.waitForIdle()}
    private fun objectAt(file:File)=json.parseToJsonElement(file.readText()).jsonObject
    private fun owners(obj:JsonObject)=obj.getValue("entries").jsonArray.map{it.jsonObject.getValue("futureEntry").jsonObject.getValue("owner").jsonPrimitive.content}
    @Test fun unknownFieldConflictOffersAndPerformsSaveAsNewThroughTheRealScreen(){
        val first=editor();rule.runOnUiThread{first.name="Retained draft copy"};createDraft(first);first.viewModelScope.cancel()
        book.writeText(book.readText().replace("2e+05","3e+05"));val newer=book.readBytes();val beforeDraft=draftFile.readBytes()
        val vm=editor();var backs=0;show(vm){backs++}
        rule.onNodeWithText("恢复草稿").performClick();rule.onNodeWithContentDescription("保存").performClick()
        await{!vm.isSaving.value&&vm.draftError!=null};tree("conflict")
        assertArrayEquals(newer,book.readBytes());assertArrayEquals(beforeDraft,draftFile.readBytes());assertEquals(0,backs)
        rule.onNodeWithText("另存为新书").assertExists().performClick()
        await{backs==1};rule.waitForIdle();assertEquals(1,backs);assertArrayEquals(newer,book.readBytes())
        val copies=book.parentFile!!.listFiles().orEmpty().filter{it.extension=="json"&&it.name!="w.json"}
        assertEquals(1,copies.size);assertTrue(copies.single().readText().contains("2e+05"))
        assertEquals(listOf("left","right"),owners(objectAt(copies.single())));assertFalse(draftFile.exists())
        note("actual Save -> conflict dialog -> Save As New -> success; newer original bytes preserved; copied retained owners")
    }
    @Test fun actualBackDuringCleanupPromptsThenSavesTheNewDraftInsteadOfLeaving(){
        val vm=editor();rule.runOnUiThread{vm.description="Persisted draft"};createDraft(vm)
        var backs=0;show(vm){backs++}
        rule.onNode(hasSetTextAction() and hasText("Persisted draft")).performTextReplacement("Formal snapshot")
        val storage=app.worldBookRepository.javaClass.getDeclaredField("storage").apply{isAccessible=true}.get(app.worldBookRepository) as JsonFileStorage
        @Suppress("UNCHECKED_CAST")
        val locks=JsonFileStorage::class.java.getDeclaredField("entityMutexes").apply{isAccessible=true}.get(storage) as ConcurrentHashMap<String,Mutex>
        val real=locks.getValue("edit_drafts");val queued=CompletableDeferred<Unit>();var held=false
        locks["edit_drafts"]=object:Mutex by real{
            override suspend fun lock(owner:Any?){
                if(!queued.isCompleted&&Thread.currentThread().stackTrace.any{it.methodName.contains("deleteRepresentationIfUnchanged")}){
                    check(real.tryLock());held=true;queued.complete(Unit)
                };real.lock(owner)
            }
        }
        try{
            rule.onNodeWithContentDescription("保存").performClick();await{queued.isCompleted}
            assertEquals("Formal snapshot",objectAt(book).getValue("description").jsonPrimitive.content)
            rule.onNode(hasSetTextAction() and hasText("Formal snapshot")).performTextReplacement("New edit during cleanup")
            rule.onNodeWithContentDescription("返回").performClick();tree("back-during-cleanup")
            assertEquals("Actual screen Back must not bypass the unsaved exit dialog",0,backs)
            rule.onNodeWithText("退出编辑").assertExists();rule.onNodeWithText("保存草稿并退出").assertExists()
            real.unlock();held=false;locks["edit_drafts"]=real;await{!vm.isSaving.value};assertEquals(0,backs)
            rule.onNodeWithText("保存草稿并退出").performClick();await{backs==1};assertEquals(1,backs)
            val payload=objectAt(draftFile).getValue("worldBookPayload").jsonObject
            assertEquals("New edit during cleanup",payload.getValue("description").jsonPrimitive.content)
            assertEquals(listOf("left","right"),owners(payload));assertNotNull(payload["futureRoot"])
            assertEquals("Formal snapshot",objectAt(book).getValue("description").jsonPrimitive.content)
            note("actual description input and Back while real delete waits -> exit dialog -> Save Draft and Exit; new text cold-read")
        }finally{if(held)real.unlock();locks["edit_drafts"]=real}
    }
    @Test fun normalScreenSaveExitsOnceAndDoesNotLeaveADirtyDraft(){
        val vm=editor();var backs=0;show(vm){backs++}
        rule.onNode(hasSetTextAction() and hasText("Synthetic book")).performTextReplacement("Ordinary saved book")
        rule.onNodeWithContentDescription("保存").performClick();await{backs==1};rule.waitForIdle()
        assertEquals(1,backs);assertFalse(vm.hasLocalChanges);assertFalse(vm.hasUnsavedDraftChanges);assertFalse(draftFile.exists())
        val saved=objectAt(book);assertEquals("Ordinary saved book",saved.getValue("name").jsonPrimitive.content)
        assertEquals(listOf("left","right"),owners(saved));assertNotNull(saved["futureRoot"])
        note("normal actual top Save -> exactly one navigation, clean flags/no draft, raw root/owners preserved")
    }
    @Test fun actualEntryDialogTypingIsAutoSavedAndColdRestoreKeepsThePendingText(){
        val before=book.readBytes();val vm=editor();var backs=0;show(vm){backs++}
        rule.onAllNodesWithContentDescription("编辑世界书条目：未命名条目").onFirst().performScrollTo().performClick()
        rule.onNode(hasSetTextAction() and hasText("First") and hasAnyAncestor(isDialog()))
            .performTextReplacement("Pending modal input")
        // CbInput intentionally forwards its TextFieldState through snapshotFlow.
        // Wait for the real parent callback, not just the semantics edit action.
        rule.waitForIdle();await{vm.entryModalState?.content=="Pending modal input"}
        assertEquals("Pending modal input",vm.entryModalState!!.content);tree("typed-modal")
        assertTrue("Actual dialog typing must count as an unsaved local edit",vm.hasLocalChanges)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(700))
        await{draftFile.exists()};rule.waitForIdle()
        val draft=objectAt(draftFile)
        val modal=json.parseToJsonElement(draft.getValue("openModalState").jsonPrimitive.content).jsonObject
        assertEquals("Pending modal input",modal.getValue("content").jsonPrimitive.content)
        assertArrayEquals(before,book.readBytes());assertEquals(0,backs)
        val payload=draft.getValue("worldBookPayload").jsonObject
        assertEquals(listOf("left","right"),owners(payload));assertNotNull(payload["futureRoot"])
        assertEquals("First",payload.getValue("entries").jsonArray.first().jsonObject.getValue("content").jsonPrimitive.content)
        vm.viewModelScope.cancel();val reopened=editor();assertNotNull(reopened.restoreDraft)
        rule.runOnUiThread{reopened.restoreDraft()}
        assertEquals("Pending modal input",reopened.entryModalState!!.content)
        note("actual visible Edit entry -> dialog text input -> real 600ms auto-draft callback -> disk; new VM restores pending UI text, formal book untouched")
    }
}
