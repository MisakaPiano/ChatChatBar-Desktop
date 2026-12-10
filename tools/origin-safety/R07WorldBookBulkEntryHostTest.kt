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
class R07WorldBookBulkEntryHostTest {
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
        if (method.methodName == "characterImportKeepsExistingRowOwnerAndDoesNotDonateItToNewRow") {
            File(app.filesDir, "entities/character_cards/synthetic-source.json").also {
                it.parentFile!!.mkdirs()
                it.writeText("""{"id":"synthetic-source","name":"Synthetic card","greeting":"Hello","createdAt":1,"updatedAt":1,"characters":[{"id":"person-a","name":"Imported","appearance":"Blue synthetic coat"},{"id":"person-b","name":"New person","appearance":"Green synthetic coat"}]}""")
            }
        }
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

    private fun owners(): List<String?> = json.parseToJsonElement(bookFile.readText()).jsonObject
        .getValue("entries").jsonArray.map {
            it.jsonObject["futureEntry"]?.jsonObject?.get("owner")?.jsonPrimitive?.content
        }

    @Suppress("UNCHECKED_CAST")
    private fun <T> state(vm: WorldBookEditViewModel, field: String): kotlinx.coroutines.flow.MutableStateFlow<T> =
        WorldBookEditViewModel::class.java.getDeclaredField(field).apply { isAccessible = true }
            .get(vm) as kotlinx.coroutines.flow.MutableStateFlow<T>

    @Test fun aiCreateCallbackAppendsNewRowsWithoutInheritingOldPayload() {
        val vm = editor()
        state<com.example.chatbar.ui.worldbook.WorldBookCreateUiState>(vm, "_createAiState").value =
            com.example.chatbar.ui.worldbook.WorldBookCreateUiState(
                candidates = listOf(com.example.chatbar.domain.worldbook.WorldBookEntryPlanCandidate(
                    "synthetic-candidate", "Created", listOf("synthetic"))),
                selectedIds = setOf("synthetic-candidate"))
        vm.applyCreateCandidates(); assertEquals(3, vm.entries.size)
        save(vm)
        assertEquals(listOf("left", "right", null), owners())
        assertEquals("Created", vm.entries.last().name)
        assertEquals("", vm.entries.last().content)
    }

    @Test fun aiFillCallbackRetainsEachExistingDuplicateRowsOwner() {
        val vm = editor()
        vm.updateEntry(0, vm.entries[0].copy(content = ""))
        vm.updateEntry(1, vm.entries[1].copy(content = ""))
        state<com.example.chatbar.ui.worldbook.WorldBookFillUiState>(vm, "_fillAiState").value =
            com.example.chatbar.ui.worldbook.WorldBookFillUiState(
                candidates = listOf(com.example.chatbar.domain.worldbook.WorldBookContentCandidate(
                    "repeat", "Filled", listOf("synthetic"), "Synthetic filled content")),
                selectedIds = setOf("repeat"))
        vm.applyFillCandidates(); save(vm)
        assertEquals(listOf("left", "right"), owners())
        val contents = json.parseToJsonElement(bookFile.readText()).jsonObject.getValue("entries")
            .jsonArray.map { it.jsonObject.getValue("content").jsonPrimitive.content }
        assertEquals(listOf("Synthetic filled content", "Synthetic filled content"), contents)
    }

    @Test fun characterImportKeepsExistingRowOwnerAndDoesNotDonateItToNewRow() {
        val vm = editor()
        drive { vm.availableCharacterCards.value.any { it.id == "synthetic-source" } }
        vm.updateEntry(0, vm.entries[0].copy(name = "Imported"))
        val result = checkNotNull(vm.importCharacterCardCharacters("synthetic-source", setOf("person-a", "person-b")))
        assertEquals(1, result.createdCount); assertEquals(1, result.updatedCount)
        save(vm)
        assertEquals(listOf("left", "right", null), owners())
        assertTrue(vm.entries[0].content.contains("Blue synthetic coat"))
        assertEquals("Second", vm.entries[1].content)
        assertTrue(vm.entries[2].content.contains("Green synthetic coat"))
        assertTrue(bookFile.readText().contains("2e+05"))
    }
}
