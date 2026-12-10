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
class WorldBookRetainedSourceHostTest {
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

    @Test fun durableDraftAfterHotDeleteCanColdReopenAndRecoverWithoutRevivingOldId() {
        seed(); val vm = editor()
        vm.updateEntry(0, vm.entries[0].copy(content = "Second")); vm.deleteEntry(1)
        vm.name = "Recoverable draft"
        runBlocking { app.worldBookRepository.delete("w") }
        draft(vm)
        assertFalse(bookFile.exists()); assertTrue(draftFile.exists())
        assertEquals(listOf("left"), owners(payload()))
        assertTrue(draftFile.readText().contains("2e+05"))
        assertTrue("Durable draft replaces the ephemeral original", snapshots().isEmpty())
        vm.viewModelScope.cancel(); drive { vm.viewModelScope.coroutineContext[Job]!!.isCompleted }
        coldRepositories()
        val reopened = editor()
        assertTrue(reopened.sourceDeleted)
        assertEquals("Recoverable draft", reopened.name)
        assertEquals("Second", reopened.entries.single().content)
        save(reopened, asNew = true)
        val recovered = find("Recoverable draft")
        assertFalse(bookFile.exists()); assertFalse(draftFile.exists())
        assertEquals(listOf("left"), owners(json.parseToJsonElement(recovered.readText()).jsonObject))
        assertTrue(recovered.readText().contains("2e+05"))
    }

    @Test fun managementDiscardAfterOriginalDeletionDoesNotResurrectCapturedDraft() {
        seed(); val vm = editor(); vm.name = "Discarded recovered draft"
        runBlocking { app.worldBookRepository.delete("w") }; draft(vm)
        assertTrue(draftFile.exists()); assertTrue(snapshots().isEmpty())
        runBlocking { app.editorDraftRepository.delete("world_book_w", requireSuccess = true) }
        drive { vm.draftReady && !vm.hasLocalChanges && vm.name.isBlank() }
        var done = false; vm.saveDraftAndExit { done = true }; drive { done }
        assertFalse(bookFile.exists()); assertFalse(draftFile.exists()); assertTrue(snapshots().isEmpty())
    }

    @Test fun formalPublicationRetainsItsOwnNewSourceForLaterHotDeletion() {
        seed(); val vm = editor()
        vm.updateEntry(0, vm.entries[0].copy(content = "First saved edit")); save(vm)
        assertEquals(1, snapshots().size)
        vm.updateEntry(0, vm.entries[0].copy(content = "Edit after formal save"))
        runBlocking { app.worldBookRepository.delete("w") }
        vm.name = "Recovery after formal save"; save(vm, asNew = true)
        val recovered = json.parseToJsonElement(find(vm.name).readText()).jsonObject
        assertEquals(listOf("left", "right"), owners(recovered))
        assertEquals("Edit after formal save", recovered.getValue("entries").jsonArray[0].jsonObject.getValue("content").jsonPrimitive.content)
        assertFalse(bookFile.exists()); assertEquals(1, snapshots().size)
    }

    @Test fun retiringOwnerKeepsAdmittedReadPinnedAgainstOrphanCleanup(): Unit = runBlocking {
        seed(); val owner = app.worldBookRepository.createEditSourceOwner()
        val record = app.worldBookRepository.getForEdit("w", owner)!!
        var admitted: File? = null
        app.jsonFileStorage.withEntityRepresentations(setOf("world_books")) {
            admitted = sourceFile(record.source)
            owner.close()
            assertTrue(admitted!!.isFile)
            val other = app.worldBookRepository.createEditSourceOwner()
            try {
                other.capture(bookFile, record.source.copy(retained = null)) { }
                assertTrue("Other owner cleanup must leave the live locked snapshot", admitted!!.isFile)
            } finally { other.close() }
            assertEquals(record.source.rawSha256,
                com.example.chatbar.data.local.PreservedEntityJson.rawHash(sourceFile(record.source)))
        }
        assertFalse(admitted!!.exists()); assertTrue(snapshots().isEmpty())
        assertEquals(raw, bookFile.readText())
    }

    @Test fun forgedTamperedAndClosedSourcesNeverFallBackToLiveOriginal(): Unit = runBlocking {
        seed(); val owner = app.worldBookRepository.createEditSourceOwner()
        try {
            val record = app.worldBookRepository.getForEdit("w", owner)!!
            suspend fun refused(source: com.example.chatbar.data.local.EntityEditSource, id: String) {
                val error = runCatching {
                    app.worldBookRepository.saveFromEditorRepresentation(record.value.copy(id = id),
                        origin(source), null, record.unownedFingerprint) { }
                }.exceptionOrNull()
                assertTrue("Invalid source must be rejected: $id", error is java.io.IOException)
                assertFalse(File(bookFile.parentFile, "$id.json").exists())
                assertEquals(raw, bookFile.readText())
            }
            refused(record.source.copy(rawSha256 = "0".repeat(64)), "forged-hash")
            refused(record.source.copy(id = "other-source"), "forged-id")
            refused(record.source.copy(payloadField = "worldBookPayload"), "forged-field")
            snapshots().single().writeText(raw.replace("2e+05", "4e+05"))
            refused(record.source, "tampered")
            owner.close()
            assertTrue(snapshots().isEmpty())
            refused(record.source, "closed-owner")
        } finally { owner.close() }
    }

    @Test fun capturedSourceCannotAuthorizeAnotherStorageRoot(): Unit = runBlocking {
        seed(); val owner = app.worldBookRepository.createEditSourceOwner()
        try {
            val record = app.worldBookRepository.getForEdit("w", owner)!!
            val otherRoot = File(app.cacheDir, "synthetic-other-root").apply { mkdirs() }
            val context = object : ContextWrapper(app) { override fun getFilesDir() = otherRoot }
            val other = WorldBookRepository(com.example.chatbar.data.local.JsonFileStorage(context))
            val error = runCatching {
                other.saveFromEditorRepresentation(record.value.copy(id = "other-root-copy"),
                    origin(record.source), null, record.unownedFingerprint) { }
            }.exceptionOrNull()
            assertTrue(error is java.io.IOException)
            assertFalse(File(otherRoot, "entities/world_books/other-root-copy.json").exists())
            assertEquals(raw, bookFile.readText())
        } finally { owner.close() }
    }

    @Test fun preparedCaptureRefusalLeavesOriginalAndReleasesOnlyProvisionalCopy(): Unit = runBlocking {
        seed(); val owner = app.worldBookRepository.createEditSourceOwner()
        try {
            val record = app.worldBookRepository.getForEdit("w", owner)!!
            val liveTarget = app.worldBookRepository.getForEdit("w")!!
            val error = runCatching {
                app.worldBookRepository.saveFromEditorRepresentation(record.value.copy(name = "Blocked"),
                    origin(record.source), liveTarget.source, record.unownedFingerprint, owner) {
                    if (snapshots().size > 1) throw java.io.IOException("synthetic precommit capture refusal")
                }
            }.exceptionOrNull()
            assertTrue(error is java.io.IOException); assertEquals(raw, bookFile.readText())
            assertEquals(1, snapshots().size)
            app.worldBookRepository.saveFromEditorRepresentation(record.value.copy(id = "surviving-source"),
                origin(record.source), null, record.unownedFingerprint) { }
            assertTrue(File(bookFile.parentFile, "surviving-source.json").readText().contains("2e+05"))
        } finally { owner.close() }
        assertTrue(snapshots().isEmpty())
    }

    @Test fun cancellationAfterPreparedCaptureRetiresProvisionalCopy(): Unit = runBlocking {
        seed(); val owner = app.worldBookRepository.createEditSourceOwner()
        try {
            val record = app.worldBookRepository.getForEdit("w", owner)!!
            val liveTarget = app.worldBookRepository.getForEdit("w")!!
            val writing = async {
                val caller = currentCoroutineContext()
                app.worldBookRepository.saveFromEditorRepresentation(record.value.copy(name = "Cancelled"),
                    origin(record.source), liveTarget.source, record.unownedFingerprint, owner) {
                    if (snapshots().size > 1) caller.cancel()
                    caller.ensureActive()
                }
            }
            val failure = runCatching { writing.await() }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertEquals(raw, bookFile.readText()); assertEquals(1, snapshots().size)
        } finally { owner.close() }
        assertTrue(snapshots().isEmpty())
    }

    @Test fun retainedReceiptCannotServeAsPermissionToOverwriteNewerLiveVersion(): Unit = runBlocking {
        seed(); val owner = app.worldBookRepository.createEditSourceOwner()
        try {
            val record = app.worldBookRepository.getForEdit("w", owner)!!
            bookFile.writeText(raw.replace("2e+05", "3e+05")); val newer = bookFile.readBytes()
            val failure = runCatching {
                app.worldBookRepository.saveFromEditorRepresentation(record.value.copy(name = "Stale receipt"),
                    origin(record.source), record.source, record.unownedFingerprint, owner) { }
            }.exceptionOrNull()
            assertArrayEquals("Expected target must be checked against the live file, not its retained copy", newer, bookFile.readBytes())
            assertTrue(failure is java.io.IOException)
        } finally { owner.close() }
    }

    @Test fun emptyNewBookStillSavesTwiceAndReleasesSupersededSnapshots() {
        val vm = WorldBookEditViewModel(null, "synthetic-empty").also { models.add(it); drive { it.draftReady } }
        vm.name = "Empty new book"; save(vm)
        assertTrue(vm.entries.isEmpty()); assertEquals(1, snapshots().size)
        vm.name = "Renamed empty book"; vm.scheduleDraftSave(); save(vm)
        assertTrue(vm.entries.isEmpty()); assertEquals(1, snapshots().size)
        assertFalse(File(app.filesDir, "entities/edit_drafts/world_book_new.json").exists())
        vm.viewModelScope.cancel(); drive { vm.viewModelScope.coroutineContext[Job]!!.isCompleted }
        assertTrue(snapshots().isEmpty())
    }

    @Test fun retainedReceiptStillWorksAsVersionTokenForAnUnchangedLiveTarget(): Unit = runBlocking {
        seed(); val owner = app.worldBookRepository.createEditSourceOwner()
        try {
            val first = app.worldBookRepository.getForEdit("w", owner)!!
            val second = app.worldBookRepository.saveFromEditorRepresentation(first.value.copy(name = "Second version"),
                origin(first.source), first.source, first.unownedFingerprint, owner) { }
            owner.keepOnly(second.source.retained)
            assertEquals(1, snapshots().size)
            val third = app.worldBookRepository.saveFromEditorRepresentation(second.value.copy(name = "Third version"),
                origin(second.source), second.source, second.unownedFingerprint, owner) { }
            owner.keepOnly(third.source.retained)
            assertEquals("Third version", json.parseToJsonElement(bookFile.readText()).jsonObject.getValue("name").jsonPrimitive.content)
            assertEquals(listOf("left", "right"), owners(json.parseToJsonElement(bookFile.readText()).jsonObject))
            assertTrue(bookFile.readText().contains("2e+05")); assertEquals(1, snapshots().size)
        } finally { owner.close() }
        assertTrue(snapshots().isEmpty())
    }

    @Test fun retainedTargetReceiptCannotRecreateADeletedLiveIdButCanRecoverANewCopy(): Unit = runBlocking {
        seed(); val owner = app.worldBookRepository.createEditSourceOwner()
        try {
            val record = app.worldBookRepository.getForEdit("w", owner)!!
            app.worldBookRepository.delete("w")
            val error = runCatching {
                app.worldBookRepository.saveFromEditorRepresentation(record.value,
                    origin(record.source), record.source, record.unownedFingerprint, owner) { }
            }.exceptionOrNull()
            assertTrue(error is java.io.IOException); assertFalse(bookFile.exists())
            app.worldBookRepository.saveFromEditorRepresentation(record.value.copy(id = "explicit-recovery"),
                origin(record.source), null, record.unownedFingerprint) { }
            assertTrue(File(bookFile.parentFile, "explicit-recovery.json").readText().contains("2e+05"))
            assertFalse(bookFile.exists())
        } finally { owner.close() }
    }

    @Test fun actualPublicationCapturesReceiptBeforeObserverCancellationAndThenReleasesOnVmCompletion() {
        seed(); val vm = editor(); runBlocking { app.worldBookRepository.getAll() }
        val listening = CompletableDeferred<Unit>(); val published = CompletableDeferred<Unit>()
        var snapshotReadyAtSignal = false; var success = false
        val observer = CoroutineScope(Dispatchers.Unconfined).launch {
            app.jsonFileStorage.observeAll("world_books", com.example.chatbar.data.local.entity.WorldBook.serializer()).collect { values ->
                if (values.any { it.id == "w" && it.name == "Synthetic book" }) listening.complete(Unit)
                if (!published.isCompleted && values.any { it.id == "w" && it.name == "Committed before cancellation" }) {
                    val committedHash = com.example.chatbar.data.local.PreservedEntityJson.rawHash(bookFile)
                    snapshotReadyAtSignal = snapshots().any {
                        com.example.chatbar.data.local.PreservedEntityJson.rawHash(it) == committedHash
                    }
                    published.complete(Unit)
                    vm.viewModelScope.cancel()
                }
            }
        }
        try {
            drive { listening.isCompleted }
            vm.name = "Committed before cancellation"; vm.save(onSuccess = { success = true })
            drive { published.isCompleted && !vm.isSaving.value && vm.viewModelScope.coroutineContext[Job]!!.isCompleted }
            assertTrue("Exact committed source must already be retained at the actual storage signal", snapshotReadyAtSignal)
            assertFalse(success)
            val persisted = json.parseToJsonElement(bookFile.readText()).jsonObject
            assertEquals("Committed before cancellation", persisted.getValue("name").jsonPrimitive.content)
            assertEquals(listOf("left", "right"), owners(persisted))
            assertTrue(bookFile.readText().contains("2e+05"))
            assertEquals("Committed before cancellation", runBlocking { app.worldBookRepository.getAll() }.single().name)
            assertTrue(snapshots().isEmpty()); assertFalse(draftFile.exists())
        } finally { observer.cancel() }
    }
}
