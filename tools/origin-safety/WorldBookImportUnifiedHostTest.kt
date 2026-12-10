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
import com.example.chatbar.data.local.EntityItemOrigins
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
class WorldBookImportUnifiedHostTest {
    private lateinit var app: ChatBarApp
    private var originalHandler:Thread.UncaughtExceptionHandler?=null
    private val uncaught=java.util.concurrent.CopyOnWriteArrayList<Throwable>()
    private val models=mutableListOf<WorldBookEditViewModel>()
    private val json=Json{ignoreUnknownKeys=true}
    private val raw="""{"id":"w","name":"Synthetic book","createdAt":1,"updatedAt":1,"futureRoot":{"raw":2e+05},"entries":[{"id":"repeat","content":"First","futureEntry":{"owner":"left"}},{"id":"repeat","content":"Second","futureEntry":{"owner":"right"}}]}"""
    private val bookFile get()=File(app.filesDir,"entities/world_books/w.json")
    private val draftFile get()=File(app.filesDir,"entities/edit_drafts/world_book_w.json")
    @Before fun setup() {
        originalHandler=Thread.getDefaultUncaughtExceptionHandler()
        // Keep unexpected background failures visible as failing test evidence;
        // the real crash reporter must not terminate the host JVM before XML.
        Thread.setDefaultUncaughtExceptionHandler { _, failure -> uncaught.add(failure);failure.printStackTrace() }
        val base=RuntimeEnvironment.getApplication()
        app=ChatBarApp()
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext",Context::class.java).apply{isAccessible=true}.invoke(app,base)
        ChatBarApp::class.java.getDeclaredField("instance").apply{isAccessible=true}.set(null,app)
        // Same established host-bootstrap boundary: real dependency constructors,
        // no onCreate/community/bootstrap or generation action.
        // This fixture exercises the real editor/repositories after startup.
        // Startup migration is a separate known PR25 dependency, not silently
        // included in an import/clear pass. Cancel only the fixture-owned app
        // background scope before constructors schedule bootstrap; VM scope is real.
        app.applicationScope.cancel()
        seed();card() // No asynchronous startup rewrite races this chosen input.
        ChatBarApp::class.java.getDeclaredMethod("initializeDependencies").apply{isAccessible=true}.invoke(app)
    }
    @After fun stop() {
        models.forEach{it.viewModelScope.cancel()}
        try {
            if(::app.isInitialized){app.applicationScope.cancel();runCatching{app.voicePlaybackController.stop()}}
            assertTrue("Unexpected background failures: "+uncaught.joinToString(),uncaught.isEmpty())
        } finally {Thread.setDefaultUncaughtExceptionHandler(originalHandler)}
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
        writeText("""{"id":"source-card","name":"Synthetic source","greeting":"Synthetic","editMode":"STRUCTURED","createdAt":1,"updatedAt":1,"futureRoot":{"raw":2e+05},"characters":[{"id":"left","name":"Left","profile":"Retained summary","appearance":"Imported appearance","futurePerson":{"owner":"left"}},{"id":"left","name":"Left","profile":"Retained summary","appearance":"Imported appearance","futurePerson":{"owner":"right"}}]}""")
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


    private fun importedUnified():Pair<WorldBookEditViewModel,File> {
        seed();val file=card()
        val source=runBlocking{app.characterRepository.getForEdit("source-card")}!!
        runBlocking{app.characterRepository.saveWithItemOrigins(source.value.copy(mergeCharacterInfo=true,
            characters=source.value.characters.map{it.copy(unifiedInfo="Unified imported text",imagePrompt="Retained image prompt")}),
            EntityItemOrigins(source.source,mapOf("/characters" to listOf(0,1))))}
        val vm=editor();drive{vm.availableCharacterCards.value.any{it.id=="source-card"&&it.usesUnifiedCharacterInfo}}
        assertNotNull(vm.importCharacterCardCharacters("source-card",setOf("left")))
        assertTrue(vm.entries.any{it.content.contains("Unified imported text")})
        return vm to file
    }
    @Test fun unifiedImportClearsOnlyTheSelectedUnifiedTextAndKeepsSegmentedDataAndOwners() {
        val (vm,file)=importedUnified();assertTrue(clear(vm).isSuccess)
        val people=json.parseToJsonElement(file.readText()).jsonObject.getValue("characters").jsonArray.map{it.jsonObject}
        assertEquals(listOf("left","right"),people.map{it.getValue("futurePerson").jsonObject.getValue("owner").jsonPrimitive.content})
        assertEquals("",people[0]["unifiedInfo"]?.jsonPrimitive?.content.orEmpty())
        assertEquals("Unified imported text",people[1].getValue("unifiedInfo").jsonPrimitive.content)
        assertTrue(people.all{it.getValue("profile").jsonPrimitive.content=="Retained summary"})
        assertTrue(people.all{it.getValue("appearance").jsonPrimitive.content=="Imported appearance"})
        assertTrue(people.all{it.getValue("imagePrompt").jsonPrimitive.content=="Retained image prompt"})
    }
    @Test fun switchingAwayFromTheImportedUnifiedModeCannotClearItsNowDifferentFieldSet() {
        val (vm,file)=importedUnified()
        val source=runBlocking{app.characterRepository.getForEdit("source-card")}!!
        runBlocking{app.characterRepository.saveWithItemOrigins(source.value.copy(mergeCharacterInfo=false),
            EntityItemOrigins(source.source,mapOf("/characters" to listOf(0,1))))}
        val before=file.readBytes();assertTrue(clear(vm).isFailure);assertArrayEquals(before,file.readBytes())
        val people=runBlocking{app.characterRepository.getById("source-card")}!!.characters
        assertTrue(people.all{it.unifiedInfo=="Unified imported text"&&it.appearance=="Imported appearance"})
    }
}
