package com.example.chatbar.data.repository

import com.example.chatbar.data.local.entity.DocumentInfo
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import android.os.Looper
import androidx.lifecycle.viewModelScope
import com.example.chatbar.ChatBarApp
import com.example.chatbar.ui.character.CharacterEditViewModel
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.MutableStateFlow
import com.example.chatbar.ui.character.CharacterAutoFillUiState
import com.example.chatbar.ui.character.CharacterRewriteUiState
import com.example.chatbar.domain.card.CharacterAutoFillDraft
import com.example.chatbar.domain.card.CharacterAutoFillCharacterDraft
import com.example.chatbar.domain.card.CharacterRewriteDraft
import com.example.chatbar.domain.card.CharacterRewriteCharacterDraft
import com.example.chatbar.domain.draft.CharacterOpenModalState
import com.example.chatbar.domain.draft.CharacterOpenModalKind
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
class R07DocumentColdWitnessHostTest {
    @get:Rule val method = TestName()
    private lateinit var app: ChatBarApp
    private lateinit var fixtureAssets: AssetManager
    private lateinit var fixtureArchive: File
    private val models = mutableListOf<CharacterEditViewModel>()
    private val uncaught = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
    private var originalHandler: Thread.UncaughtExceptionHandler? = null
    private val json = Json { ignoreUnknownKeys = true }
    private val raw = """{"id":"c","name":"Synthetic card","greeting":"Synthetic opening","momentsEnabled":false,"createdAt":1,"updatedAt":1,"futureRoot":{"raw":2e+05},"characters":[{"id":"repeat","name":"First","profile":"First profile","futurePerson":{"owner":"left"}},{"id":"repeat","name":"Second","profile":"Second profile","futurePerson":{"owner":"right"}}]}"""
    private lateinit var left: File
    private lateinit var right: File
    private lateinit var initialFirst: JsonObject
    private val cardFile get() = File(app.filesDir, "entities/character_cards/c.json")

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
        // Files and card are wholly synthetic and seeded before repository snapshots.
        left = File(app.filesDir, "documents/left.txt").apply { parentFile!!.mkdirs(); writeText("LEFT ORIGINAL") }
        right = File(app.filesDir, "documents/right.txt").apply { writeText("RIGHT ORIGINAL") }
        val leftDoc = DocumentInfo("repeated", "left.txt", left.absolutePath, "txt", 1L)
        val rightDoc = if (method.methodName == "identicalKnownDocumentsKeepSelectedRawOwner") leftDoc.copy()
            else DocumentInfo(if (method.methodName.startsWith("unique")) "other" else "repeated",
                "right.txt", right.absolutePath, "txt", 2L)
        fun row(doc: DocumentInfo, owner: String) = JsonObject(
            json.encodeToJsonElement(DocumentInfo.serializer(), doc).jsonObject +
                ("futureDocument" to buildJsonObject { put("owner", owner) }))
        val input = json.parseToJsonElement(raw).jsonObject
        val documentRows = mutableListOf(row(leftDoc, "left"), row(rightDoc, "right"))
        if (method.methodName == "survivingSelectionFollowsOtherRowRemovalThroughColdDraft") {
            val spare = File(app.filesDir, "documents/spare.txt").apply { writeText("SPARE ORIGINAL") }
            documentRows.add(row(DocumentInfo("spare", "spare.txt", spare.absolutePath, "txt", 3L), "spare"))
        }
        val seed = JsonObject(input + ("customDocuments" to JsonArray(documentRows)))
        cardFile.parentFile!!.mkdirs(); cardFile.writeText(seed.toString())
        initialFirst = seed.getValue("customDocuments").jsonArray[0].jsonObject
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

    private fun editor() = CharacterEditViewModel("c", "synthetic-r07-character-save").also {
        models.add(it); drive { it.draftReady }
    }

    private fun save(vm: CharacterEditViewModel, asNew: Boolean = false) {
        assertTrue("Synthetic final input must be valid: ${vm.validateForSave()}", vm.validateForSave().isEmpty())
        var success = false
        vm.saveCharacterCard(onSuccess = { success = true }, saveAsNew = asNew)
        drive { success || (!vm.isSaving.value && vm.indexingStatus.value?.startsWith("角色卡保存失败") == true) }
        assertTrue("Actual legal Save handler must succeed; status=${vm.indexingStatus.value}", success)
    }

    private fun assertRawOwners(file: File, expected: List<String?>) {
        val saved = json.parseToJsonElement(file.readText()).jsonObject
        val owners = saved.getValue("characters").jsonArray.map {
            it.jsonObject["futurePerson"]?.jsonObject?.get("owner")?.jsonPrimitive?.content
        }
        assertEquals("Original row ownership must survive actual save", expected, owners)
        assertNotNull("Unmodeled root payload must survive", saved["futureRoot"])
        assertTrue("Unchanged raw numeric token must survive", file.readText().contains("2e+05"))
    }

    private fun draft(vm: CharacterEditViewModel): File {
        var done = false
        vm.saveDraftAndExit { done = true }
        drive { done || (!vm.isSaving.value && vm.indexingStatus.value?.contains("草稿") == true) }
        assertTrue("Actual valid draft save must succeed; status=${vm.indexingStatus.value}", done)
        return File(app.filesDir, "entities/edit_drafts/character_card_c.json").also {
            assertTrue(it.isFile)
            assertTrue(it.readText().contains("futureRoot"))
        }
    }


    // Baseline481 Screen called updateOpenModalState directly; the candidate Screen
    // calls openDocumentForEdit to capture the actual row. This version adapter
    // chooses that production entry, not a replacement implementation of its policy.
    private fun open(vm: CharacterEditViewModel, document: DocumentInfo) {
        val content = File(document.filePath).readText()
        val entry = vm.javaClass.methods.singleOrNull { it.name == "openDocumentForEdit" && it.parameterCount == 2 }
        if (entry == null) vm.updateOpenModalState(CharacterOpenModalState(
            CharacterOpenModalKind.EDIT_DOCUMENT, documentId = document.id,
            documentName = document.fileName, documentContent = content))
        else assertEquals(true, entry.invoke(vm, document, content))
    }
    private fun selectedOnRestore(vm: CharacterEditViewModel): DocumentInfo? {
        val entry = vm.javaClass.methods.singleOrNull { it.name == "documentForOpenModal" && it.parameterCount == 0 }
        return if (entry != null) entry.invoke(vm) as DocumentInfo?
        else vm.restoredOpenModalState?.documentId?.let { id -> vm.documentsList.firstOrNull { it.id == id } }
    }
    private fun update(vm: CharacterEditViewModel, document: DocumentInfo, name: String = "right-edited.txt", body: String = "RIGHT EDITED") {
        var done = false
        vm.updateDocument(document, name, body) { done = true }
        drive { done || (!vm.isSaving.value && vm.indexingStatus.value?.startsWith("参考文档保存失败") == true) }
        assertTrue("Actual document commit must succeed: ${vm.indexingStatus.value}", done)
    }
    private fun rows() = json.parseToJsonElement(cardFile.readText()).jsonObject.getValue("customDocuments").jsonArray
    private fun close(vm: CharacterEditViewModel) {
        val job = checkNotNull(vm.viewModelScope.coroutineContext[kotlinx.coroutines.Job])
        vm.viewModelScope.cancel(); drive { job.isCompleted }
    }
    private fun reopenRepositories() {
        models.forEach { close(it) }
        val context = app.baseContext
        app.applicationScope.cancel(); app.voicePlaybackController.stop()
        app = ChatBarApp(); app.applicationScope.cancel()
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
            .apply { isAccessible = true }.invoke(app, context)
        ChatBarApp::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, app)
        ChatBarApp::class.java.getDeclaredMethod("initializeDependencies").apply { isAccessible = true }.invoke(app)
    }
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    private fun assertFirstUntouchedAndSecondUpdated() {
        val saved = rows()
        val first = saved[0].jsonObject
        assertEquals("First document DTO must be unchanged, including declared defaults",
            json.decodeFromJsonElement(DocumentInfo.serializer(), initialFirst),
            json.decodeFromJsonElement(DocumentInfo.serializer(), first))
        val descriptor = DocumentInfo.serializer().descriptor
        val declared = (0 until descriptor.elementsCount).map { descriptor.getElementName(it) }.toSet()
        assertEquals("Every unmodeled member of the first original row must survive unchanged",
            JsonObject(initialFirst.filterKeys { it !in declared }),
            JsonObject(first.filterKeys { it !in declared }))
        assertArrayEquals("Original first document bytes must not change",
            "LEFT ORIGINAL".toByteArray(Charsets.UTF_8), left.readBytes())
        assertEquals("right", saved[1].jsonObject.getValue("futureDocument").jsonObject.getValue("owner").jsonPrimitive.content)
        assertEquals("right-edited.txt", saved[1].jsonObject.getValue("fileName").jsonPrimitive.content)
        assertEquals("RIGHT EDITED", File(saved[1].jsonObject.getValue("filePath").jsonPrimitive.content).readText())
        val cold = runBlocking { CharacterRepository(com.example.chatbar.data.local.JsonFileStorage(app)).getById("c")!! }
        assertEquals("left.txt", cold.customDocuments[0].fileName)
        assertEquals("right-edited.txt", cold.customDocuments[1].fileName)
    }
    private fun reject(vm: CharacterEditViewModel, doc: DocumentInfo) {
        val before = vm.documentsList.toList(); val formal = cardFile.readBytes()
        var done = false
        val pending = checkNotNull(vm.openModalState)
        vm.updateDocument(doc, pending.documentName, pending.documentContent) { done = true }
        drive { done || (!vm.isSaving.value && vm.indexingStatus.value?.startsWith("参考文档保存失败") == true) }
        assertFalse("Invalid selection must not commit into another row", done)
        assertEquals(before, vm.documentsList.toList())
        assertArrayEquals(formal, cardFile.readBytes())
        assertEquals("LEFT ORIGINAL", left.readText()); assertEquals("RIGHT ORIGINAL", right.readText())
    }


    /** Ordinary public VM API state, not a claim of a pure Screen gesture repro. */
    @Test fun sameTokenReplacementRemainsInvalidAfterColdDraft() {
        val first = editor(); val selected = first.documentsList[1]
        val formalBytes = cardFile.readBytes()
        open(first, selected)
        val pendingName = "UNCONFIRMED_NAME.txt"
        first.updateOpenModalState(checkNotNull(first.openModalState).copy(
            documentName = pendingName, documentContent = "UNCONFIRMED_M"))
        // The real completion callback signals done but does not clear the modal,
        // equivalent to the default empty callback for this API state boundary.
        // Confirm a real document edit R2 while the earlier modal still holds M.
        update(first, selected, "confirmed.txt", "CONFIRMED_R2")
        val confirmed = first.documentsList[1]
        assertNotEquals(selected.filePath, confirmed.filePath)
        assertEquals("CONFIRMED_R2", File(confirmed.filePath).readText())
        assertEquals(pendingName, checkNotNull(first.openModalState).documentName)
        assertEquals("UNCONFIRMED_M", checkNotNull(first.openModalState).documentContent)
        reject(first, confirmed) // hot original-value witness is already invalid
        assertEquals(pendingName, checkNotNull(first.openModalState).documentName)
        assertEquals("UNCONFIRMED_M", checkNotNull(first.openModalState).documentContent)
        val durable = draft(first); val durableBytes = durable.readBytes()
        reopenRepositories()
        val cold = editor(); assertNotNull(cold.restoreDraft); cold.restoreDraft()
        assertEquals(pendingName, checkNotNull(cold.openModalState).documentName)
        assertEquals("UNCONFIRMED_M", checkNotNull(cold.openModalState).documentContent)
        assertEquals(confirmed.filePath, cold.documentsList[1].filePath)
        // Parent33 re-grants permission here from position+ID. A fixed version
        // must reject the same supported API call, not silently bind to R2.
        reject(cold, cold.documentsList[1])
        assertNull(selectedOnRestore(cold))
        assertArrayEquals(formalBytes, cardFile.readBytes())
        assertArrayEquals(durableBytes, durable.readBytes())
        assertEquals("CONFIRMED_R2", File(confirmed.filePath).readText())
        assertEquals(pendingName, checkNotNull(cold.openModalState).documentName)
        assertEquals("UNCONFIRMED_M", checkNotNull(cold.openModalState).documentContent)
        val payload = json.parseToJsonElement(durable.readText()).jsonObject.getValue("characterPayload").jsonObject
        val documents = payload.getValue("customDocuments").jsonArray
        assertEquals(listOf("left", "right"), documents.map {
            it.jsonObject.getValue("futureDocument").jsonObject.getValue("owner").jsonPrimitive.content
        })
    }

    @Test fun derivedIndexUpdateKeepsColdDocumentSelection() {
        val first = editor(); val selected = first.documentsList[1]
        open(first, selected)
        first.updateOpenModalState(checkNotNull(first.openModalState).copy(
            documentName = "right-edited.txt", documentContent = "RIGHT EDITED"))
        // Controlled derived-state input, not a paid embedding/indexing call.
        first.documentsList[1] = selected.copy(contentHash = "synthetic-index-hash",
            indexedHash = "synthetic-index-hash", ragStatus = "INDEXED", ragChunkCount = 2,
            ragIndexedAt = 10L, ragError = null)
        draft(first); reopenRepositories()
        val cold = editor(); assertNotNull(cold.restoreDraft); cold.restoreDraft()
        val row = checkNotNull(selectedOnRestore(cold))
        assertEquals("right.txt", row.fileName)
        update(cold, row, checkNotNull(cold.openModalState).documentName,
            checkNotNull(cold.openModalState).documentContent)
        cold.updateOpenModalState(null); save(cold)
        assertFirstUntouchedAndSecondUpdated()
    }

    @Test fun survivingSelectionFollowsOtherRowRemovalThroughColdDraft() {
        val first = editor(); val selected = first.documentsList[1]
        val spare = first.documentsList[2]; val spareBytes = File(spare.filePath).readBytes()
        open(first, selected)
        first.updateOpenModalState(checkNotNull(first.openModalState).copy(
            documentName = "right-edited.txt", documentContent = "RIGHT EDITED"))
        first.deleteDocument(first.documentsList[0])
        drive { first.documentsList.size == 2 && !first.isSaving.value }
        assertEquals(selected.filePath, first.documentsList[0].filePath)
        draft(first); reopenRepositories()
        val cold = editor(); assertNotNull(cold.restoreDraft); cold.restoreDraft()
        val row = checkNotNull(selectedOnRestore(cold))
        assertEquals(selected.filePath, row.filePath)
        assertEquals(row, cold.documentsList[0])
        update(cold, row, checkNotNull(cold.openModalState).documentName,
            checkNotNull(cold.openModalState).documentContent)
        cold.updateOpenModalState(null); save(cold)
        val records = rows()
        assertEquals(2, records.size)
        assertEquals(listOf("right", "spare"), records.map {
            it.jsonObject.getValue("futureDocument").jsonObject.getValue("owner").jsonPrimitive.content
        })
        assertEquals("right-edited.txt", records[0].jsonObject.getValue("fileName").jsonPrimitive.content)
        assertEquals("RIGHT EDITED", File(records[0].jsonObject.getValue("filePath").jsonPrimitive.content).readText())
        val stored = runBlocking { CharacterRepository(com.example.chatbar.data.local.JsonFileStorage(app)).getById("c")!! }
        assertEquals(spare, stored.customDocuments[1])
        assertArrayEquals(spareBytes, File(stored.customDocuments[1].filePath).readBytes())
    }
}
