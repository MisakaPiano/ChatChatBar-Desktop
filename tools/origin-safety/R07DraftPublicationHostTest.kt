package com.example.chatbar.data.repository

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import android.os.Looper
import androidx.lifecycle.viewModelScope
import com.example.chatbar.ChatBarApp
import com.example.chatbar.ui.worldbook.WorldBookEditViewModel
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TestName
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Real Save button ViewModel methods, synthetic isolated host context; no UI/device claim. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28], application=Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class R07DraftPublicationHostTest {
    @get:Rule val method = TestName()
    private lateinit var app: ChatBarApp
    private lateinit var fixtureAssets: AssetManager
    private lateinit var fixtureArchive: File
    private val models = mutableListOf<androidx.lifecycle.ViewModel>()
    private val uncaught = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
    private var originalHandler: Thread.UncaughtExceptionHandler? = null
    private val json = Json { ignoreUnknownKeys = true }
    private val raw = """{"id":"w","name":"Synthetic book","createdAt":1,"updatedAt":1,"futureRoot":{"raw":2e+05},"entries":[{"id":"repeat","content":"First","futureEntry":{"owner":"left"}},{"id":"repeat","content":"Second","futureEntry":{"owner":"right"}}]}"""
    private val bookFile get() = File(app.filesDir, "entities/world_books/w.json")

    @Before fun setup() {
        originalHandler = Thread.getDefaultUncaughtExceptionHandler()
        // Preserve unexpected background exceptions as failing test evidence,
        // instead of letting the worker exit before JUnit can report the cause.
        Thread.setDefaultUncaughtExceptionHandler { _, failure ->
            uncaught.add(failure); failure.printStackTrace()
        }
        val base = RuntimeEnvironment.getApplication()
        app = ChatBarApp()
        // Exercise editing after startup, not unrelated preset/bootstrap jobs.
        // Only this fixture-owned application scope is cancelled; VM scope is real.
        app.applicationScope.cancel()
        fixtureArchive = File.createTempFile("r07-synthetic-assets-", ".zip", base.cacheDir)
        ZipOutputStream(fixtureArchive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("assets/presets/manifest.json"))
            zip.write(json.encodeToString(com.example.chatbar.data.local.entity.PresetManifest.serializer(),
                com.example.chatbar.data.local.entity.PresetManifest()).toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        fixtureAssets = AssetManager::class.java.getDeclaredConstructor().newInstance()
        val cookie = AssetManager::class.java.getDeclaredMethod("addAssetPath", String::class.java)
            .apply { isAccessible = true }.invoke(fixtureAssets, fixtureArchive.absolutePath) as Int
        check(cookie > 0)
        val context = object : ContextWrapper(base) { override fun getAssets() = fixtureAssets }
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
            .apply { isAccessible = true }.invoke(app, context)
        ChatBarApp::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, app)
        // Seed before dependency constructors can take their initial repository snapshot.
        val input = if (method.methodName == "uniqueEntrySaveKeepsBothOwnersAndRootData")
            raw.replace("\"id\":\"repeat\",\"content\":\"Second\"", "\"id\":\"other\",\"content\":\"Second\"") else raw
        bookFile.parentFile!!.mkdirs(); bookFile.writeText(input)
        File(bookFile.parentFile, "b.json").writeText(raw.replace("\"id\":\"w\"", "\"id\":\"b\"")
            .replace("Synthetic book", "Other book"))
        ChatBarApp::class.java.getDeclaredMethod("initializeDependencies").apply { isAccessible = true }.invoke(app)
    }

    @After fun stop() {
        try {
            models.forEach { it.viewModelScope.cancel() }
            if (::app.isInitialized) {
                app.applicationScope.cancel()
                runCatching { app.voicePlaybackController.stop() }
            }
            if (uncaught.isNotEmpty()) throw AssertionError("Unexpected background failure", uncaught.first())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(originalHandler)
            if (::fixtureAssets.isInitialized) fixtureAssets.close()
            if (::fixtureArchive.isInitialized) check(fixtureArchive.delete() || !fixtureArchive.exists())
        }
    }

    private fun drive(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 20_000_000_000L
        while (!condition() && uncaught.isEmpty() && System.nanoTime() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle(); Thread.yield()
        }
        if (uncaught.isNotEmpty()) throw AssertionError("Unexpected background failure while driving actual editor", uncaught.first())
        assertTrue("Actual editor did not reach the required state", condition())
    }

    private fun editor() = WorldBookEditViewModel("w", "synthetic-r07-save").also {
        models.add(it); drive { it.draftReady }
    }

    private fun save(vm: WorldBookEditViewModel) {
        var success = false
        vm.save(onSuccess = { success = true })
        drive { success || (!vm.isSaving.value && vm.draftError != null) }
        assertTrue("Actual legal editor save must succeed; error=${vm.draftError}", success)
    }


    private val drafts get() = app.editorDraftRepository
    private fun draft(id: String, name: String = "Draft") = drafts.formatDraft(
        targetId = id, draftSessionId = "synthetic-publication-$id",
        payload = com.example.chatbar.data.local.entity.FormatCard(id=id,name=name,content="Retain body",createdAt=1), base=null)
    private fun draftFile(id: String) = File(app.filesDir, "entities/edit_drafts/$id.json")
    private fun seedPair(): Pair<com.example.chatbar.data.local.entity.EditorDraft, com.example.chatbar.data.local.entity.EditorDraft> =
        kotlinx.coroutines.runBlocking {
            val a=drafts.save(draft("a"));val b=drafts.save(draft("b"))
            drafts.getAll() // Complete normal startup before the controlled sibling failure.
            a to b
        }
    private fun corrupt(draft: com.example.chatbar.data.local.entity.EditorDraft): ByteArray {
        draftFile(draft.id).writeText("{synthetic-broken-sibling")
        return draftFile(draft.id).readBytes()
    }
    private fun warmIds() = kotlinx.coroutines.runBlocking { drafts.getAll().map { it.id }.toSet() }
    @Suppress("UNCHECKED_CAST")
    private fun warning() = kotlinx.coroutines.runBlocking {
        val projection = EditorDraftRepository::class.java.getDeclaredField("projection")
            .apply { isAccessible=true }.get(drafts) as PublishedEntityCache<com.example.chatbar.data.local.entity.EditorDraft>
        projection.refreshWarning.first()
    }

    @Test fun ordinarySaveKeepsCommittedResultAndUnreadableSiblingsLastGoodValue() {
        val (a,b)=seedPair(); val bytes=corrupt(b)
        var saved: com.example.chatbar.data.local.entity.EditorDraft?=null
        val error=runCatching { kotlinx.coroutines.runBlocking { saved=drafts.save(a.copy(openModalState="new-modal")) } }.exceptionOrNull()
        assertEquals("new-modal", kotlinx.coroutines.runBlocking { drafts.getById(a.id) }!!.openModalState)
        assertArrayEquals(bytes,draftFile(b.id).readBytes())
        assertNull("Committed write must not fail because its sibling cannot refresh",error)
        assertEquals(setOf(a.id,b.id),warmIds());assertFalse(warning().isNullOrBlank())
        assertEquals(saved,kotlinx.coroutines.runBlocking { drafts.getById(a.id) })
    }

    @Test fun conditionalSaveAdoptsNewReceiptAndCanSaveAgainWithoutReopening() {
        val (a,b)=seedPair();val originalB=draftFile(b.id).readBytes();val broken=corrupt(b)
        val snapshots=com.example.chatbar.domain.draft.EditorDraftSnapshots().apply { current=a }
        var first:com.example.chatbar.data.local.entity.EditorDraft?=null
        val error=runCatching { kotlinx.coroutines.runBlocking {
            first=snapshots.save(drafts,a.copy(openModalState="first-change"),a)
        }}.exceptionOrNull()
        assertEquals("first-change",kotlinx.coroutines.runBlocking { drafts.getById(a.id) }!!.openModalState)
        assertArrayEquals(broken,draftFile(b.id).readBytes())
        assertNull("Commit must advance the callers receipt despite an unreadable sibling",error)
        assertEquals(first,snapshots.current)
        val second=kotlinx.coroutines.runBlocking { snapshots.save(drafts,checkNotNull(first).copy(openModalState="second-change"),first) }
        assertNotNull(second);assertEquals(second,snapshots.current)
        assertEquals("second-change",kotlinx.coroutines.runBlocking { drafts.getById(a.id) }!!.openModalState)
        assertEquals(setOf(a.id,b.id),warmIds());assertFalse(warning().isNullOrBlank())
        draftFile(b.id).writeBytes(originalB)
        kotlinx.coroutines.runBlocking { drafts.save(checkNotNull(second)) }
        assertNull(warning());assertArrayEquals(originalB,draftFile(b.id).readBytes())
    }

    @Test fun committedDeleteReturnsNormallyAndKeepsUnreadableSibling() {
        val (a,b)=seedPair();val broken=corrupt(b)
        val error=runCatching { kotlinx.coroutines.runBlocking { drafts.delete(a.id,requireSuccess=true) } }.exceptionOrNull()
        assertFalse(draftFile(a.id).exists());assertArrayEquals(broken,draftFile(b.id).readBytes())
        assertNull("Deletion already committed; refresh failure is not a failed deletion",error)
        assertEquals(setOf(b.id),warmIds());assertFalse(warning().isNullOrBlank())
    }

    @Test fun conditionalDeleteProtectsNewerDraftThenReportsActualCommittedRemoval() {
        val (a,b)=seedPair()
        val newer=kotlinx.coroutines.runBlocking { drafts.save(a.copy(openModalState="newer")) }
        val currentBytes=draftFile(a.id).readBytes();val broken=corrupt(b)
        assertFalse(kotlinx.coroutines.runBlocking { drafts.deleteIfUnchanged(a) })
        assertArrayEquals(currentBytes,draftFile(a.id).readBytes())
        var deleted=false
        val error=runCatching { kotlinx.coroutines.runBlocking { deleted=drafts.deleteIfUnchanged(newer) } }.exceptionOrNull()
        assertFalse(draftFile(a.id).exists());assertArrayEquals(broken,draftFile(b.id).readBytes())
        assertNull("Conditional deletion must return the actual committed result",error)
        assertTrue(deleted);assertEquals(setOf(b.id),warmIds());assertFalse(warning().isNullOrBlank())
    }

    @Test fun unreadableTargetBeforeCommitStillThrowsAndDoesNotOverwriteBytes() {
        val (a,b)=seedPair();val untouchedB=draftFile(b.id).readBytes();val broken=corrupt(a)
        val error=runCatching { kotlinx.coroutines.runBlocking { drafts.saveIfUnchanged(a.copy(openModalState="must-not-write"),a) } }.exceptionOrNull()
        assertTrue("Real precommit read failure must still propagate",error is java.io.IOException)
        assertArrayEquals(broken,draftFile(a.id).readBytes());assertArrayEquals(untouchedB,draftFile(b.id).readBytes())
        assertEquals(setOf(a.id,b.id),warmIds());assertNull(warning())
    }

    @Test fun cancelledRequestWaitingForDraftLockCannotPublish() {
        val (a,b)=seedPair();val beforeA=draftFile(a.id).readBytes();val beforeB=draftFile(b.id).readBytes()
        val mutex=EditorDraftRepository::class.java.getDeclaredField("mutationMutex")
            .apply { isAccessible=true }.get(drafts) as kotlinx.coroutines.sync.Mutex
        kotlinx.coroutines.runBlocking {
            mutex.lock()
            val writer=launch(start=kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                drafts.save(a.copy(openModalState="cancelled"))
            }
            writer.cancel();mutex.unlock();writer.join();assertTrue(writer.isCancelled)
        }
        assertArrayEquals(beforeA,draftFile(a.id).readBytes());assertArrayEquals(beforeB,draftFile(b.id).readBytes())
        assertEquals(setOf(a.id,b.id),warmIds());assertNull(warning())
    }

    @Test fun actualFormatSaveDraftAndExitAcceptsReceiptAndSubsequentEdit() {
        val (_,b)=seedPair()
        val base=com.example.chatbar.data.local.entity.FormatCard(id="format",name="Formal",content="Original",createdAt=1)
        kotlinx.coroutines.runBlocking {
            app.formatCardRepository.save(base)
            drafts.save(drafts.formatDraft(base.id,"synthetic-format",base.copy(name="Saved draft"),base))
        }
        val vm=com.example.chatbar.ui.format.FormatCardEditViewModel(base.id,"synthetic-format").also { models.add(it) }
        drive { vm.draftReady };assertNotNull(vm.restoreDraft);vm.restoreDraft()
        val broken=corrupt(b)
        vm.name="First update";vm.scheduleDraftSave();var done=false;vm.saveDraftAndExit { done=true }
        drive { done || vm.draftError!=null }
        val id=EditorDraftRepository.draftId(com.example.chatbar.data.local.entity.EditorDraftType.FORMAT_CARD,base.id)
        assertEquals("First update",kotlinx.coroutines.runBlocking { drafts.getById(id) }!!.formatPayload!!.name)
        assertArrayEquals(broken,draftFile(b.id).readBytes())
        assertTrue("Actual format exit must succeed after commit, error=${vm.draftError}",done)
        vm.name="Second update";vm.scheduleDraftSave();done=false;vm.saveDraftAndExit { done=true }
        drive { done || vm.draftError!=null };assertTrue("Same editor must keep its new expected receipt",done)
        assertEquals("Second update",kotlinx.coroutines.runBlocking { drafts.getById(id) }!!.formatPayload!!.name)
        assertArrayEquals(broken,draftFile(b.id).readBytes())
    }

    @Test fun actualCharacterSaveDraftAndExitAcceptsReceiptAndSubsequentEdit() {
        val (_,b)=seedPair()
        val base=com.example.chatbar.data.local.entity.CharacterCard(id="character",name="Formal",greeting="Synthetic greeting",createdAt=1,updatedAt=1)
        kotlinx.coroutines.runBlocking {
            app.characterRepository.save(base)
            drafts.save(drafts.characterDraft(base.id,"synthetic-character",base.copy(name="Saved draft"),base,emptyList(),emptyList(),emptyList()))
        }
        val vm=com.example.chatbar.ui.character.CharacterEditViewModel(base.id,"synthetic-character").also { models.add(it) }
        drive { vm.draftReady };assertNotNull(vm.restoreDraft);vm.restoreDraft()
        val broken=corrupt(b)
        vm.name="First update";var done=false;vm.saveDraftAndExit { done=true }
        drive { done || !vm.isSaving.value }
        val id=EditorDraftRepository.draftId(com.example.chatbar.data.local.entity.EditorDraftType.CHARACTER_CARD,base.id)
        assertEquals("First update",kotlinx.coroutines.runBlocking { drafts.getById(id) }!!.characterPayload!!.name)
        assertArrayEquals(broken,draftFile(b.id).readBytes())
        assertTrue("Actual character exit must accept the committed draft receipt",done)
        vm.name="Second update";done=false;vm.saveDraftAndExit { done=true }
        drive { done || !vm.isSaving.value };assertTrue("Same character editor must save with its new receipt",done)
        assertEquals("Second update",kotlinx.coroutines.runBlocking { drafts.getById(id) }!!.characterPayload!!.name)
        assertArrayEquals(broken,draftFile(b.id).readBytes())
    }
}
