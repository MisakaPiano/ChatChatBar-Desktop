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
class WorldBookOriginTargetHostTest {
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

    @Test fun wholeBookOriginCannotOverwriteAnUnrelatedExistingTarget(): Unit = runBlocking {
        seed()
        val targetFile = File(bookFile.parentFile, "target.json")
        targetFile.writeText(raw.replace("\"id\":\"w\"", "\"id\":\"target\"")
            .replace("Synthetic book", "Unrelated target").replace("2e+05", "9e+05"))
        val original = bookFile.readBytes()
        val targetOriginal = targetFile.readBytes()
        val source = app.worldBookRepository.getForEdit("w")!!
        val target = app.worldBookRepository.getForEdit("target")!!
        val planned = source.value.copy(id = "target", name = "Unrelated target")
        val failure = runCatching {
            app.worldBookRepository.saveFromEditorRepresentation(planned,
                com.example.chatbar.data.local.EntityItemOrigins(source.source,
                    mapOf("/entries" to listOf(0, 1))), target.source, source.unownedFingerprint) { }
        }.exceptionOrNull()
        assertArrayEquals(original, bookFile.readBytes())
        assertArrayEquals("Whole-book provenance must not replace another target's unknown data", targetOriginal, targetFile.readBytes())
        assertTrue("Cross-identity write must be refused", failure is java.io.IOException)
    }

    @Test fun wholeBookOriginCanStillMakeAnExplicitMissingNewCopy(): Unit = runBlocking {
        seed()
        val original = bookFile.readBytes()
        val source = app.worldBookRepository.getForEdit("w")!!
        val planned = source.value.copy(id = "new-copy", name = "New copy",
            entries = listOf(source.value.entries[0].copy(content = "Second")))
        app.worldBookRepository.saveFromEditorRepresentation(planned,
            com.example.chatbar.data.local.EntityItemOrigins(source.source,
                mapOf("/entries" to listOf(0))), null, source.unownedFingerprint) { }
        val copy = File(bookFile.parentFile, "new-copy.json")
        assertEquals(listOf("left"), owners(json.parseToJsonElement(copy.readText()).jsonObject))
        assertTrue(copy.readText().contains("2e+05"))
        assertArrayEquals(original, bookFile.readBytes())
    }

    @Test fun wholeBookOriginCanStillEditItsUnchangedOriginal(): Unit = runBlocking {
        seed()
        val source = app.worldBookRepository.getForEdit("w")!!
        val planned = source.value.copy(name = "Changed name",
            entries = listOf(source.value.entries[0].copy(content = "Second")))
        app.worldBookRepository.saveFromEditorRepresentation(planned,
            com.example.chatbar.data.local.EntityItemOrigins(source.source,
                mapOf("/entries" to listOf(0))), source.source, source.unownedFingerprint) { }
        val actual = json.parseToJsonElement(bookFile.readText()).jsonObject
        assertEquals("Changed name", actual.getValue("name").jsonPrimitive.content)
        assertEquals(listOf("left"), owners(actual))
        assertTrue(bookFile.readText().contains("2e+05"))
        assertFalse(draftFile.exists())
    }
}
