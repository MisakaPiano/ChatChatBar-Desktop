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
class R07CopyPublicationHostTest {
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

    @Test fun committedManagementCopyReportsSuccessAndWarningWithoutLosingAnyExistingRows() {
        val repo = app.worldBookRepository
        kotlinx.coroutines.runBlocking {
            repo.save(com.example.chatbar.data.local.entity.WorldBook(id = "bad", name = "Readable before copy", createdAt = 1, updatedAt = 1))
            repo.getAll()
        }
        val bad = File(bookFile.parentFile, "bad.json")
        val originalBad = bad.readBytes(); val originalSource = bookFile.readBytes()
        bad.writeText("{synthetic-controlled-read-failure")
        val corrupt = bad.readBytes()
        try {
            var copy: com.example.chatbar.data.local.entity.WorldBook? = null
            var failure: Throwable? = null
            kotlinx.coroutines.runBlocking {
                try { copy = com.example.chatbar.domain.card.WorldBookTransferService(repo, json).duplicate("w") }
                catch (error: Exception) { failure = error }
            }
            val newFiles = checkNotNull(bookFile.parentFile!!.listFiles()).filter {
                it.name.endsWith(".json") && it.name !in setOf("w.json", "bad.json") }
            assertEquals("The controlled copy really committed exactly one new formal file", 1, newFiles.size)
            assertArrayEquals(originalSource, bookFile.readBytes())
            assertArrayEquals(corrupt, bad.readBytes())
            assertTrue("Committed copy must return success; refresh failure belongs to warning, actual=${failure?.message}", copy != null && failure == null)
            val committed = checkNotNull(copy)
            assertTrue(File(bookFile.parentFile, "${committed.id}.json").isFile)
            assertEquals(setOf("w", "bad", committed.id), kotlinx.coroutines.runBlocking { repo.getAll() }.map { it.id }.toSet())
            assertFalse(kotlinx.coroutines.runBlocking { repo.refreshWarning.first() }.isNullOrBlank())
            bad.writeBytes(originalBad)
            kotlinx.coroutines.runBlocking { repo.save(committed.copy(description = "Readable retry")) }
            assertNull(kotlinx.coroutines.runBlocking { repo.refreshWarning.first() })
            assertArrayEquals(originalSource, bookFile.readBytes())
            assertArrayEquals(originalBad, bad.readBytes())
        } finally { bad.writeBytes(originalBad) }
    }
}
