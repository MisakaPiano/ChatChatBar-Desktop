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
class WorldBookOrphanDraftManageHostUiTest {
    @get:Rule val rule=createAndroidComposeRule<ComponentActivity>()
    @get:Rule val method=TestName()
    private lateinit var app:ChatBarApp
    private val models=mutableListOf<androidx.lifecycle.ViewModel>()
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
        // Keep unrelated public preset import and community fetch outside this synthetic fixture.
        app.presetCatalogService.javaClass.getDeclaredField("initialized").apply{isAccessible=true}.setBoolean(app.presetCatalogService,true)
        book.parentFile!!.mkdirs();book.writeText(raw)
        note("real WorldBookEditScreen; synthetic data; SDK28 native-graphics host, not phone/emulator; no API")
    }
    @After fun stop(){models.forEach{it.viewModelScope.cancel()};await{models.all{it.viewModelScope.coroutineContext[Job]?.isCompleted!=false}};if(::app.isInitialized){app.applicationScope.cancel();runCatching{app.voicePlaybackController.stop()}}}
    private fun await(condition:()->Boolean){rule.waitUntil(20_000){Shadows.shadowOf(Looper.getMainLooper()).idle();condition()}}
    private fun editor():WorldBookEditViewModel=rule.runOnUiThread{WorldBookEditViewModel("w","synthetic-screen").also{models.add(it)}}.also{vm->await{vm.draftReady}}
    private fun createDraft(vm:WorldBookEditViewModel){
        var done=false;rule.runOnUiThread{vm.scheduleDraftSave();vm.saveDraftAndExit{done=true}}
        await{done||vm.draftError!=null};assertTrue("Synthetic preparation must save actual raw draft: ${vm.draftError}",done)
    }
    private fun show(vm:WorldBookEditViewModel,onBack:()->Unit){rule.setContent{ChatBarTheme{WorldBookEditScreen("w",onBack=onBack,viewModel=vm)}};rule.waitForIdle()}
    private fun objectAt(file:File)=json.parseToJsonElement(file.readText()).jsonObject
    private fun owners(obj:JsonObject)=obj.getValue("entries").jsonArray.map{it.jsonObject.getValue("futureEntry").jsonObject.getValue("owner").jsonPrimitive.content}

    private fun preparedDraft(orphan: Boolean, title: String): WorldBookEditViewModel {
        val vm = editor(); rule.runOnUiThread { vm.name = title }; createDraft(vm)
        if (orphan) runBlocking { app.worldBookRepository.delete("w") }
        assertTrue(draftFile.exists())
        return vm
    }

    private fun manager() = rule.runOnUiThread {
        com.example.chatbar.ui.manage.ManageViewModel().also { models.add(it) }
    }.also { vm -> await { vm.editorDrafts.value.any { it.id == "world_book_w" } } }

    @Test fun actualManagementListOpensDetachedEditDraftAndRealScreenRecoversItsRawData() {
        val originalEditor = preparedDraft(true, "Recoverable synthetic editor")
        originalEditor.viewModelScope.cancel()
        await { originalEditor.viewModelScope.coroutineContext[Job]!!.isCompleted }
        val draftBytes = draftFile.readBytes(); val manage = manager()
        val route = androidx.compose.runtime.mutableStateOf<com.example.chatbar.WorldBookEditRoute?>(null)
        var opened: WorldBookEditViewModel? = null; var backs = 0
        rule.setContent {
            ChatBarTheme {
                val target = route.value
                if (target == null) com.example.chatbar.ui.manage.ManageScreen(
                    onNavigate = { key -> route.value = key as com.example.chatbar.WorldBookEditRoute },
                    viewModel = manage)
                else {
                    val editor = androidx.compose.runtime.remember(target) {
                        WorldBookEditViewModel(target.worldBookId, target.draftId).also { models.add(it); opened = it }
                    }
                    WorldBookEditScreen(target.worldBookId, target.draftId,
                        onBack = { backs++ }, viewModel = editor)
                }
            }
        }
        rule.onNodeWithText("世界书").performClick(); rule.waitForIdle()
        assertTrue(manage.worldBooks.value.isEmpty())
        assertTrue(manage.editorDrafts.value.any { it.id == "world_book_w" && !it.isNew && it.targetId == "w" })
        assertArrayEquals(draftBytes, draftFile.readBytes())
        tree("management-orphan-list")
        rule.onNodeWithText("Recoverable synthetic editor").assertExists().performClick()
        await { opened?.draftReady == true }
        assertEquals("w", route.value!!.worldBookId)
        assertEquals("synthetic-screen", route.value!!.draftId)
        assertTrue(opened!!.sourceDeleted)
        assertArrayEquals(draftBytes, draftFile.readBytes())
        tree("detached-editor-opened")
        rule.onNodeWithContentDescription("保存").performClick(); await { backs == 1 }
        assertEquals(1, backs); assertFalse(book.exists()); assertFalse(draftFile.exists())
        val copies = book.parentFile!!.listFiles().orEmpty().filter { it.extension == "json" }
        assertEquals(1, copies.size); assertTrue(copies.single().readText().contains("2e+05"))
        assertEquals(listOf("left", "right"), owners(objectAt(copies.single())))
        note("actual Manage world-book tab -> detached EDIT draft row -> real route -> real editor Save -> new ID; no old-ID resurrection, raw root/owners retained; no Nav3/phone claim")
    }

    @Test fun normalExistingBookDraftStaysOnItsBookAndIndependentNewDraftRemainsVisible() {
        preparedDraft(false, "Existing-book edit draft")
        val beforeBook = book.readBytes(); val beforeDraft = draftFile.readBytes()
        val fresh = rule.runOnUiThread { WorldBookEditViewModel(null, "synthetic-independent").also { models.add(it) } }
        await { fresh.draftReady }
        rule.runOnUiThread { fresh.name = "Independent synthetic new draft" }; createDraft(fresh)
        val newFile = File(app.filesDir, "entities/edit_drafts/world_book_new.json"); val newBytes = newFile.readBytes()
        val manage = manager()
        rule.setContent { ChatBarTheme { com.example.chatbar.ui.manage.ManageScreen(onNavigate = {}, viewModel = manage) } }
        rule.onNodeWithText("世界书").performClick(); rule.waitForIdle()
        rule.onNodeWithText("Independent synthetic new draft").assertExists()
        rule.onNodeWithText("Synthetic book").assertExists()
        rule.onNodeWithText("Existing-book edit draft").assertDoesNotExist()
        rule.onAllNodesWithText("有草稿").assertCountEquals(1)
        assertArrayEquals(beforeBook, book.readBytes()); assertArrayEquals(beforeDraft, draftFile.readBytes())
        assertArrayEquals(newBytes, newFile.readBytes())
        note("existing EDIT remains attached once; independent CREATE remains visible; all three original files byte-identical")
    }

    @Test fun actualManagementDiscardInvalidatesOpenDetachedEditorWithoutRecreatingDraft() {
        val retained = preparedDraft(true, "Detached draft to discard")
        val manage = manager()
        rule.setContent { ChatBarTheme { com.example.chatbar.ui.manage.ManageScreen(onNavigate = {}, viewModel = manage) } }
        rule.onNodeWithText("世界书").performClick(); rule.waitForIdle()
        rule.onNodeWithText("Detached draft to discard").assertExists()
        rule.onNodeWithContentDescription("清除草稿").performClick()
        rule.onNodeWithText("清除").performClick()
        await { !draftFile.exists() && retained.draftReady && !retained.hasLocalChanges && retained.name.isBlank() }
        rule.waitForIdle(); rule.onNodeWithText("Detached draft to discard").assertDoesNotExist()
        var exited = false; rule.runOnUiThread { retained.saveDraftAndExit { exited = true } }; await { exited }
        assertFalse(book.exists()); assertFalse(draftFile.exists())
        assertFalse(File(app.filesDir, "entities/edit_drafts/world_book_new.json").exists())
        note("actual Manage row Clear draft -> actual confirmation/ManageVM CAS delete -> retained editor reset; exit creates no draft or old book")
    }
}
