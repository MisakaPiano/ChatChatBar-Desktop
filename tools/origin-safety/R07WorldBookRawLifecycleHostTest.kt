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
class R07WorldBookRawLifecycleHostTest {
    @get:Rule val method = TestName()
    private lateinit var app: ChatBarApp
    private lateinit var fixtureAssets: AssetManager
    private lateinit var fixtureArchive: File
    private val models = mutableListOf<WorldBookEditViewModel>()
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

    private fun payload(file: File = bookFile) = json.parseToJsonElement(file.readText()).jsonObject
    private fun assertLeftOwner(book: JsonObject) {
        assertTrue(book.getValue("futureRoot").jsonObject.getValue("raw").jsonPrimitive.content.toDouble() == 200000.0)
        val rows = book.getValue("entries").jsonArray
        assertEquals(1, rows.size)
        assertEquals("left", rows.single().jsonObject.getValue("futureEntry").jsonObject.getValue("owner").jsonPrimitive.content)
        assertEquals("Second", rows.single().jsonObject.getValue("content").jsonPrimitive.content)
    }
    private fun edit(vm: WorldBookEditViewModel) {
        vm.updateEntry(0, vm.entries[0].copy(content = "Second")); vm.deleteEntry(1)
    }
    private fun persistDraft(vm: WorldBookEditViewModel) {
        var saved = false
        vm.saveDraftAndExit { saved = true }
        drive { saved || vm.draftError != null }
        assertTrue("Draft must actually publish; error=${vm.draftError}", saved)
    }
    private fun close(vm: WorldBookEditViewModel) {
        val job = checkNotNull(vm.viewModelScope.coroutineContext[kotlinx.coroutines.Job])
        vm.viewModelScope.cancel(); drive { job.isCompleted }
    }
    private fun reopenRepositories() {
        // New repository/storage objects over the same synthetic files; no
        // process restart claim and no in-memory editor/retained-source reuse.
        models.forEach { close(it) }
        val context = app.baseContext
        app.applicationScope.cancel(); app.voicePlaybackController.stop()
        app = ChatBarApp(); app.applicationScope.cancel()
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
            .apply { isAccessible = true }.invoke(app, context)
        ChatBarApp::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, app)
        ChatBarApp::class.java.getDeclaredMethod("initializeDependencies").apply { isAccessible = true }.invoke(app)
    }
    private fun draftFile() = kotlinx.coroutines.runBlocking {
        val draft = checkNotNull(app.editorDraftRepository.getForTarget(
            com.example.chatbar.data.local.entity.EditorDraftType.WORLD_BOOK, "w"))
        File(app.filesDir, "entities/edit_drafts/${draft.id}.json")
    }
    private fun saveNew(vm: WorldBookEditViewModel) {
        var success = false
        vm.save(onSuccess = { success = true }, saveAsNew = true)
        drive { success || (!vm.isSaving.value && vm.draftError != null) }
        assertTrue("Explicit new copy must succeed; error=${vm.draftError}", success)
    }

    @Test fun rawDraftSurvivesFreshRepositoriesAndRestoredSave() {
        val vm = editor(); edit(vm); persistDraft(vm)
        val durable = draftFile()
        assertLeftOwner(payload(durable).getValue("worldBookPayload").jsonObject)
        assertTrue(durable.readText().contains("2e+05"))
        reopenRepositories()
        val reopened = editor(); assertNotNull(reopened.restoreDraft)
        reopened.restoreDraft(); save(reopened)
        assertLeftOwner(payload()); assertTrue(bookFile.readText().contains("2e+05"))
    }

    @Test fun deletedOriginalBeforeFirstDraftCanRestoreAsNewWithoutLosingRawData() {
        val vm = editor(); edit(vm)
        kotlinx.coroutines.runBlocking { app.worldBookRepository.delete("w") }
        assertFalse(bookFile.exists()); persistDraft(vm)
        assertLeftOwner(payload(draftFile()).getValue("worldBookPayload").jsonObject)
        reopenRepositories()
        val reopened = editor(); assertTrue(reopened.sourceDeleted)
        saveNew(reopened)
        assertFalse("Source deletion is not silently undone", bookFile.exists())
        val newId = checkNotNull(reopened.worldBook.value).id
        assertNotEquals("w", newId)
        assertLeftOwner(payload(File(bookFile.parentFile, "$newId.json")))
    }

    @Test fun replacedOriginalCanBeSavedAsExplicitNewCopyWithoutOverwritingNewerBytes() {
        val vm = editor(); edit(vm)
        val newer = bookFile.readText().replace("2e+05", "9e+05")
        bookFile.writeText(newer)
        saveNew(vm)
        assertEquals(newer, bookFile.readText())
        val id = checkNotNull(vm.worldBook.value).id
        assertNotEquals("w", id)
        assertLeftOwner(payload(File(bookFile.parentFile, "$id.json")))
    }

    @Test fun managementDuplicatePreservesRawPayloadWithNewDeclaredIds() {
        val original = bookFile.readBytes()
        val copy = kotlinx.coroutines.runBlocking {
            com.example.chatbar.domain.card.WorldBookTransferService(app.worldBookRepository, json).duplicate("w")
        }
        assertNotEquals("w", copy.id)
        assertEquals(2, copy.entries.map { it.id }.toSet().size)
        assertTrue(copy.entries.none { it.id == "repeat" })
        val copied = payload(File(bookFile.parentFile, "${copy.id}.json"))
        assertNotNull(copied["futureRoot"])
        val owners = copied.getValue("entries").jsonArray.map {
            it.jsonObject.getValue("futureEntry").jsonObject.getValue("owner").jsonPrimitive.content }
        assertEquals(listOf("left", "right"), owners)
        assertArrayEquals(original, bookFile.readBytes())
    }

    @Test fun explicitImportedReplacementDoesNotInheritPreviousUnknownPayload() {
        kotlinx.coroutines.runBlocking {
            com.example.chatbar.domain.card.WorldBookTransferService(app.worldBookRepository, json).overwrite(
                "w", com.example.chatbar.domain.card.WorldBookPackage(book =
                    com.example.chatbar.data.local.entity.WorldBook.create("Replacement").copy(entries = listOf(
                        com.example.chatbar.data.local.entity.WorldBookEntry(id = "fresh", content = "Imported content")))))
        }
        val result = payload()
        assertNull(result["futureRoot"])
        assertEquals("Imported content", result.getValue("entries").jsonArray.single().jsonObject.getValue("content").jsonPrimitive.content)
        assertNull(result.getValue("entries").jsonArray.single().jsonObject["futureEntry"])
    }
}
