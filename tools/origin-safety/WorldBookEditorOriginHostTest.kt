package com.example.chatbar.data.repository

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import androidx.lifecycle.viewModelScope
import com.example.chatbar.ChatBarApp
import com.example.chatbar.ui.worldbook.WorldBookEditViewModel
import java.io.File
import kotlinx.coroutines.cancel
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
class WorldBookEditorOriginHostTest {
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

    @Test fun editingFirstThenDeletingSecondKeepsItsOwnOpaqueDataThroughActualSave() {
        seed();val vm=editor();assertEquals(2,vm.entries.size)
        vm.updateEntry(0,vm.entries[0].copy(content="Second"));vm.deleteEntry(1)
        save(vm)
        val saved=json.parseToJsonElement(bookFile.readText()).jsonObject
        assertEquals("left",owner(saved));assertNotNull(saved["futureRoot"])
        assertEquals("Second",saved.getValue("entries").jsonArray.single().jsonObject.getValue("content").jsonPrimitive.content)
    }

    @Test fun draftWriteRetainsOpaquePayloadWithoutChangingTheOriginalBook() {
        seed();val original=bookFile.readBytes();val vm=editor()
        vm.name="Synthetic draft";vm.scheduleDraftSave()
        var exited=false;vm.saveDraftAndExit{exited=true}
        drive{exited||vm.draftError!=null};assertTrue("Draft save must finish: ${vm.draftError}",exited)
        assertArrayEquals(original,bookFile.readBytes())
        val payload=json.parseToJsonElement(draftFile.readText()).jsonObject.getValue("worldBookPayload").jsonObject
        assertNotNull("The actual persisted draft must retain source root data",payload["futureRoot"])
        assertEquals(listOf("left","right"),payload.getValue("entries").jsonArray.map{it.jsonObject.getValue("futureEntry").jsonObject.getValue("owner").jsonPrimitive.content})
    }

    @Test fun aColdDraftCanSaveAsNewAfterItsOriginalBookWasDeletedWithoutLosingOpaqueData() {
        draftFile.parentFile!!.mkdirs()
        draftFile.writeText("""{"id":"world_book_w","entityType":"WORLD_BOOK","mode":"EDIT","targetId":"w","draftSessionId":"prior-synthetic","createdAt":1,"updatedAt":1,"worldBookPayload":$raw}""")
        assertFalse(bookFile.exists());val vm=editor();assertTrue(vm.sourceDeleted)
        vm.name="Recovered synthetic";save(vm,asNew=true)
        val created=File(app.filesDir,"entities/world_books").listFiles().orEmpty().single{
            it.extension=="json" && json.parseToJsonElement(it.readText()).jsonObject["name"]?.jsonPrimitive?.content=="Recovered synthetic"
        }
        val saved=json.parseToJsonElement(created.readText()).jsonObject
        assertNotEquals("w",saved.getValue("id").jsonPrimitive.content)
        assertNotNull("Save-as-new must use retained draft representation",saved["futureRoot"])
        assertEquals(listOf("left","right"),saved.getValue("entries").jsonArray.map{it.jsonObject.getValue("futureEntry").jsonObject.getValue("owner").jsonPrimitive.content})
    }

    @Test fun normalUniqueEntryEditingStillSavesAndKeepsUnrelatedRootData() {
        seed(raw.replace("\"id\":\"repeat\",\"content\":\"Second\"","\"id\":\"other\",\"content\":\"Second\""))
        val vm=editor();vm.updateEntry(0,vm.entries[0].copy(content="Edited normal"));save(vm)
        val saved=json.parseToJsonElement(bookFile.readText()).jsonObject
        assertNotNull(saved["futureRoot"])
        assertEquals(listOf("left","right"),saved.getValue("entries").jsonArray.map{it.jsonObject.getValue("futureEntry").jsonObject.getValue("owner").jsonPrimitive.content})
        assertEquals("Edited normal",saved.getValue("entries").jsonArray.first().jsonObject.getValue("content").jsonPrimitive.content)
    }

    @Test fun clearingImportedCharacterSectionsKeepsEachOriginalPersonPayload() {
        seed()
        val card=File(app.filesDir,"entities/character_cards/source-card.json")
        card.parentFile!!.mkdirs()
        card.writeText("""{"id":"source-card","name":"Synthetic source","greeting":"Synthetic","editMode":"STRUCTURED","createdAt":1,"updatedAt":1,"futureRoot":{"raw":2e+05},"characters":[{"id":"repeat","name":"Left","profile":"Retained summary","appearance":"Imported appearance","futurePerson":{"owner":"left"}},{"id":"repeat","name":"Right","profile":"Retained summary","appearance":"Imported appearance","futurePerson":{"owner":"right"}}]}""")
        val vm=editor();var result:Result<Unit>?=null
        vm.clearImportedCharacterSections("source-card",setOf("repeat")){result=it}
        drive{result!=null};assertTrue("Actual clear action must succeed: $result",result!!.isSuccess)
        val saved=json.parseToJsonElement(card.readText()).jsonObject
        assertNotNull(saved["futureRoot"])
        val people=saved.getValue("characters").jsonArray.map{it.jsonObject}
        assertEquals(listOf("left","right"),people.map{it.getValue("futurePerson").jsonObject.getValue("owner").jsonPrimitive.content})
        assertTrue(people.all{it["appearance"]?.jsonPrimitive?.content.orEmpty().isBlank()})
        assertEquals(listOf("Retained summary","Retained summary"),people.map{it.getValue("profile").jsonPrimitive.content})
    }
}
