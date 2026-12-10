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
class R07DraftAdjacentBoundaryHostTest {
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

    @Test fun draftHeaderCannotRebindAnUnrelatedPayloadToAnExistingBook() {
        val target = File(bookFile.parentFile, "b.json"); val originalB = target.readBytes()
        var accepted = false
        kotlinx.coroutines.runBlocking {
            val sourceA = checkNotNull(app.worldBookRepository.getForEdit("w"))
            val existingB = checkNotNull(app.worldBookRepository.getForEdit("b"))
            val draft = app.editorDraftRepository.worldBookDraft(
                targetId = "b", draftSessionId = "synthetic-inconsistent-header",
                payload = sourceA.value, base = existingB.value, baseUnownedHash = existingB.unownedFingerprint)
            val envelope = json.encodeToJsonElement(com.example.chatbar.data.local.entity.EditorDraft.serializer(), draft)
                .jsonObject.toMutableMap()
            envelope["worldBookPayload"] = json.parseToJsonElement(bookFile.readText())
            File(app.filesDir, "entities/edit_drafts/${draft.id}.json").also {
                it.parentFile!!.mkdirs(); it.writeText(JsonObject(envelope).toString()) }
            val actual = checkNotNull(app.editorDraftRepository.getForEdit(draft.id))
            assertEquals("b", actual.value.targetId)
            assertEquals("w", actual.value.worldBookPayload!!.id)
            assertEquals(existingB.unownedFingerprint, actual.value.worldBookBaseUnownedHash)
            try {
                app.worldBookRepository.saveFromEditorRepresentation(
                    existingB.value.copy(description = "An unrelated payload must not be rebound by a header"),
                    com.example.chatbar.data.local.EntityItemOrigins(actual.source.copy(payloadField = "worldBookPayload"),
                        mapOf("/entries" to listOf(0, 1))), existingB.source,
                    actual.value.worldBookBaseUnownedHash, checkCommitAllowed = {})
                accepted = true
            } catch (_: java.io.IOException) { }
        }
        assertFalse("Matching header alone does not grant the unrelated WorldBook payload ownership of b", accepted)
        assertArrayEquals(originalB, target.readBytes())
    }

    @Test fun sharedDraftRepositoryRetainsNormalCharacterFieldsAndOnlyDeletesItsConsumedVersion() {
        kotlinx.coroutines.runBlocking {
            val repo = app.editorDraftRepository
            val card = com.example.chatbar.data.local.entity.CharacterCard(
                id = "synthetic-character", name = "Normal character draft", greeting = "Synthetic greeting",
                createdAt = 1, updatedAt = 1,
                creatorNotes = "Retain notes", tags = listOf("synthetic-tag"),
                characters = listOf(com.example.chatbar.data.local.entity.CharacterInfo(
                    id = "synthetic-person", name = "Alex", profile = "Retain profile")))
            fun draft(value: com.example.chatbar.data.local.entity.CharacterCard) = repo.characterDraft(
                targetId = value.id, draftSessionId = "synthetic-character-session", payload = value, base = value,
                draftAssetPaths = listOf("synthetic/asset.png"), pendingDeletedAssets = listOf("synthetic/old.png"),
                pendingDeletedDocumentIds = listOf("synthetic-document"), openModalState = "opaque-future-modal")
            val unrelated = repo.save(draft(card.copy(id = "unrelated", name = "Unrelated draft")))
            val otherFile = File(app.filesDir, "entities/edit_drafts/${unrelated.id}.json")
            val otherBytes = otherFile.readBytes()
            val snapshots = com.example.chatbar.domain.draft.EditorDraftSnapshots()
            val first = checkNotNull(snapshots.save(repo, draft(card), null))
            assertEquals(card, checkNotNull(repo.getById(first.id)).characterPayload)
            val update = first.copy(characterPayload = card.copy(name = "Updated normal draft"), openModalState = "opaque-next-modal")
            val second = checkNotNull(snapshots.save(repo, update, first))
            assertEquals("Retain profile", second.characterPayload!!.characters.single().profile)
            assertEquals("Retain notes", second.characterPayload!!.creatorNotes)
            assertEquals(listOf("synthetic-tag"), second.characterPayload!!.tags)
            assertEquals("opaque-next-modal", checkNotNull(repo.getById(second.id)).openModalState)
            assertEquals(first.draftAssetPaths, second.draftAssetPaths)
            assertEquals(first.pendingDeletedAssets, second.pendingDeletedAssets)
            assertEquals(first.pendingDeletedDocumentIds, second.pendingDeletedDocumentIds)
            assertFalse(repo.deleteIfUnchanged(first))
            assertEquals(second, repo.getById(second.id))
            snapshots.remove(repo, null)
            assertNull(repo.getById(second.id))
            assertEquals(unrelated, repo.getById(unrelated.id))
            assertArrayEquals(otherBytes, otherFile.readBytes())
        }
    }
}
