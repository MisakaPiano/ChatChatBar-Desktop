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
class R07DraftTargetIdentityHostTest {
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

    @Test fun draftForAnotherTargetCannotAuthorizeOverwritingExistingBookWithIdenticalUnknownData() {
        val vm = editor(); vm.updateEntry(0, vm.entries[0].copy(content = "Changed in draft A"))
        var drafted = false
        vm.saveDraftAndExit { drafted = true }; drive { drafted || vm.draftError != null }
        assertTrue("Need an actually committed raw draft", drafted)
        val target = File(bookFile.parentFile, "b.json"); val originalB = target.readBytes()
        var accepted = false
        kotlinx.coroutines.runBlocking {
            val draft = checkNotNull(app.editorDraftRepository.getForTarget(
                com.example.chatbar.data.local.entity.EditorDraftType.WORLD_BOOK, "w"))
            val source = checkNotNull(app.editorDraftRepository.getForEdit(draft.id))
            assertEquals("w", draft.targetId)
            val rawDraft = File(app.filesDir, "entities/edit_drafts/${draft.id}.json").readText()
            assertNotNull(json.parseToJsonElement(rawDraft).jsonObject.getValue("worldBookPayload").jsonObject["futureRoot"])
            val existingB = checkNotNull(app.worldBookRepository.getForEdit("b"))
            assertEquals("b", existingB.value.id)
            assertNotNull(draft.worldBookBaseUnownedHash)
            assertEquals("The distinct books intentionally have identical unowned bytes",
                draft.worldBookBaseUnownedHash, existingB.unownedFingerprint)
            val origins = com.example.chatbar.data.local.EntityItemOrigins(
                source.source.copy(payloadField = "worldBookPayload"), mapOf("/entries" to listOf(0, 1)))
            try {
                app.worldBookRepository.saveFromEditorRepresentation(
                    existingB.value.copy(description = "This write borrows another target's raw draft"),
                    origins, existingB.source, draft.worldBookBaseUnownedHash, checkCommitAllowed = {})
                accepted = true
            } catch (_: java.io.IOException) { }
        }
        assertFalse("A draft for w must not authorize replacement of existing b, even when every unknown byte matches", accepted)
        assertArrayEquals(originalB, target.readBytes())
    }

    @Test fun wholeBookSourceCannotSeedDraftBoundToAnotherExistingTarget() {
        val target = File(bookFile.parentFile, "b.json"); val originalB = target.readBytes()
        var accepted = false
        kotlinx.coroutines.runBlocking {
            val sourceA = checkNotNull(app.worldBookRepository.getForEdit("w"))
            val existingB = checkNotNull(app.worldBookRepository.getForEdit("b"))
            assertEquals(sourceA.unownedFingerprint, existingB.unownedFingerprint)
            val draft = app.editorDraftRepository.worldBookDraft(
                targetId = "b", draftSessionId = "synthetic-cross-target",
                payload = sourceA.value.copy(id = "b", description = "Wrong target draft"),
                base = existingB.value, baseUnownedHash = existingB.unownedFingerprint)
            try {
                accepted = app.editorDraftRepository.saveWorldBookRepresentation(draft, null, null,
                    com.example.chatbar.data.local.EntityItemOrigins(sourceA.source,
                        mapOf("/entries" to listOf(0, 1)))) != null
            } catch (_: java.io.IOException) { }
            assertFalse("A whole w source cannot create a draft bound to unrelated b", accepted)
            assertNull(app.editorDraftRepository.getForTarget(
                com.example.chatbar.data.local.entity.EditorDraftType.WORLD_BOOK, "b"))
        }
        assertArrayEquals(originalB, target.readBytes())
    }

    @Test fun wholeBookSourceCanSeedExplicitlyUnboundNewDraft() {
        val original = bookFile.readBytes()
        kotlinx.coroutines.runBlocking {
            assertNull(app.editorDraftRepository.getForTarget(
                com.example.chatbar.data.local.entity.EditorDraftType.WORLD_BOOK, null))
            val source = checkNotNull(app.worldBookRepository.getForEdit("w"))
            val draft = app.editorDraftRepository.worldBookDraft(
                targetId = null, draftSessionId = "synthetic-unbound-copy", payload = source.value,
                base = source.value, baseUnownedHash = source.unownedFingerprint)
            val saved = checkNotNull(app.editorDraftRepository.saveWorldBookRepresentation(draft, null, null,
                com.example.chatbar.data.local.EntityItemOrigins(source.source,
                    mapOf("/entries" to listOf(0, 1)))))
            assertNull(saved.value.targetId)
            val raw = File(app.filesDir, "entities/edit_drafts/${saved.value.id}.json").readText()
            val book = json.parseToJsonElement(raw).jsonObject.getValue("worldBookPayload").jsonObject
            assertNotNull(book["futureRoot"])
            assertEquals(listOf("left", "right"), book.getValue("entries").jsonArray.map {
                it.jsonObject.getValue("futureEntry").jsonObject.getValue("owner").jsonPrimitive.content })
        }
        assertArrayEquals(original, bookFile.readBytes())
    }
}
