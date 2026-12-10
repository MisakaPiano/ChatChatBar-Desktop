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
class R07WorldBookSaveEntryHostTest {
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

    @Test fun duplicateEntryEditThenDeletePreservesTheSurvivingOriginalOwner() {
        val vm = editor(); assertEquals(2, vm.entries.size)
        vm.updateEntry(0, vm.entries[0].copy(content = "Second")); vm.deleteEntry(1)
        save(vm)
        val saved = json.parseToJsonElement(bookFile.readText()).jsonObject
        val entry = saved.getValue("entries").jsonArray.single().jsonObject
        assertEquals("left", entry.getValue("futureEntry").jsonObject.getValue("owner").jsonPrimitive.content)
        assertEquals("Second", entry.getValue("content").jsonPrimitive.content)
        assertNotNull(saved["futureRoot"])
        assertTrue(bookFile.readText().contains("2e+05"))
    }

    @Test fun uniqueEntrySaveKeepsBothOwnersAndRootData() {
        val vm = editor(); assertEquals(listOf("repeat", "other"), vm.entries.map { it.id })
        vm.updateEntry(0, vm.entries[0].copy(content = "Edited normal"))
        save(vm)
        val saved = json.parseToJsonElement(bookFile.readText()).jsonObject
        val entries = saved.getValue("entries").jsonArray.map { it.jsonObject }
        assertEquals(listOf("left", "right"), entries.map { it.getValue("futureEntry").jsonObject.getValue("owner").jsonPrimitive.content })
        assertEquals("Edited normal", entries.first().getValue("content").jsonPrimitive.content)
        assertNotNull(saved["futureRoot"])
        assertTrue(bookFile.readText().contains("2e+05"))
    }

    private fun owners(): List<String?> = json.parseToJsonElement(bookFile.readText()).jsonObject
        .getValue("entries").jsonArray.map {
            it.jsonObject["futureEntry"]?.jsonObject?.get("owner")?.jsonPrimitive?.content
        }

    @Test fun deleteFirstRetainsTheEditedSecondRowsUnknownOwner() {
        val vm = editor()
        vm.updateEntry(1, vm.entries[1].copy(content = "First")); vm.deleteEntry(0)
        save(vm)
        assertEquals(listOf("right"), owners())
        assertEquals("First", json.parseToJsonElement(bookFile.readText()).jsonObject
            .getValue("entries").jsonArray.single().jsonObject.getValue("content").jsonPrimitive.content)
    }

    @Test fun secondSaveRebasesOriginsToTheActualPublishedOrder() {
        val vm = editor()
        vm.deleteEntry(0); save(vm)
        vm.updateEntry(0, vm.entries[0].copy(content = "Saved twice")); save(vm)
        assertEquals(listOf("right"), owners())
        assertTrue(bookFile.readText().contains("Saved twice"))
        assertTrue(bookFile.readText().contains("2e+05"))
    }

    @Test fun appendedDuplicateIdDoesNotInheritAnOldRowsUnknownFields() {
        val vm = editor()
        vm.addEntry(vm.entries[0].copy(content = "Genuinely new row")); save(vm)
        assertEquals(listOf("left", "right", null), owners())
        vm.deleteEntry(0); save(vm)
        assertEquals(listOf("right", null), owners())
    }

    @Test fun deletingAllThenAddingReusedIdKeepsRootButNotDeletedRowPayload() {
        val vm = editor(); val newRow = vm.entries[0].copy(content = "Replacement row")
        vm.deleteEntry(1); vm.deleteEntry(0); vm.addEntry(newRow); save(vm)
        assertEquals(listOf<String?>(null), owners())
        assertTrue(bookFile.readText().contains("2e+05"))
    }

    @Test fun toggleAndRepeatedSaveKeepBothDistinctUnknownOwners() {
        val vm = editor(); val before = vm.entries.map { it.enabled }
        vm.toggleEntry(1); save(vm); save(vm)
        assertEquals(listOf("left", "right"), owners())
        val enabled = json.parseToJsonElement(bookFile.readText()).jsonObject
            .getValue("entries").jsonArray.map { it.jsonObject.getValue("enabled").jsonPrimitive.boolean }
        assertEquals(listOf(before[0], !before[1]), enabled)
    }

    @Test fun changedRawSourceRejectsStaleOriginsWithoutOverwritingTheNewerFile() {
        val vm = editor()
        val newer = bookFile.readText().replace("2e+05", "3e+05")
        bookFile.writeText(newer)
        vm.updateEntry(0, vm.entries[0].copy(content = "Stale edit"))
        var success = false
        vm.save(onSuccess = { success = true })
        drive { success || (!vm.isSaving.value && vm.draftError != null) }
        assertFalse("A stale source version must not overwrite the newer file", success)
        assertNotNull(vm.draftError)
        assertEquals(newer, bookFile.readText())
    }

    @Test fun explicitDiscardReloadsOriginalRowsAndTheirSourceWitness() {
        val vm = editor()
        vm.updateEntry(0, vm.entries[0].copy(content = "Discard this")); vm.deleteEntry(1)
        var discarded = false
        vm.discardDraft { discarded = true }; drive { discarded }
        assertEquals(listOf("First", "Second"), vm.entries.map { it.content })
        vm.updateEntry(1, vm.entries[1].copy(content = "Kept after discard")); vm.deleteEntry(0)
        save(vm)
        assertEquals(listOf("right"), owners())
    }
}
