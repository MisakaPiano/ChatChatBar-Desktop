package com.example.chatbar.data.repository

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
class R07CharacterRawLifecycleHostTest {
    @get:Rule val method = TestName()
    private lateinit var app: ChatBarApp
    private lateinit var fixtureAssets: AssetManager
    private lateinit var fixtureArchive: File
    private val models = mutableListOf<CharacterEditViewModel>()
    private val uncaught = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
    private var originalHandler: Thread.UncaughtExceptionHandler? = null
    private val json = Json { ignoreUnknownKeys = true }
    private val raw = """{"id":"c","name":"Synthetic card","greeting":"Synthetic opening","momentsEnabled":false,"createdAt":1,"updatedAt":1,"futureRoot":{"raw":2e+05},"characters":[{"id":"repeat","name":"First","profile":"First profile","futurePerson":{"owner":"left"}},{"id":"repeat","name":"Second","profile":"Second profile","futurePerson":{"owner":"right"}}]}"""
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
        // Seed before dependency constructors can take their initial repository snapshot.
        val input = if (method.methodName == "uniquePersonSaveKeepsBothOwnersAndRootData")
            raw.replace("\"id\":\"repeat\",\"name\":\"Second\"", "\"id\":\"other\",\"name\":\"Second\"") else raw
        val fixture = when (method.methodName) {
            "emptyUnknownPersonSurvivesOrdinaryMetadataSave" -> input.replace("\"characters\":[", "\"characters\":[{\"id\":\"empty\",\"name\":\"\",\"futurePerson\":{\"owner\":\"hidden\"}},")
            "emptyKnownPlaceholderStillFollowsExistingPruning" -> input.replace("\"characters\":[", "\"characters\":[{\"id\":\"empty\",\"name\":\"\"},")
            "autoFillDoesNotRebindOpaqueEmptyRowToCreatedPerson", "rewriteDoesNotRebindOpaqueEmptyRowToCreatedPerson" ->
                input.substringBefore("\"characters\":[") + "\"characters\":[{\"id\":\"empty\",\"name\":\"\",\"futurePerson\":{\"owner\":\"hidden\"}}]}"
            else -> input
        }
        cardFile.parentFile!!.mkdirs(); cardFile.writeText(fixture)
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

    @Test fun secondSaveRebasesToActualPublishedSurvivorOrder() {
        val vm = editor(); vm.charactersList.removeAt(0); save(vm)
        vm.charactersList[0] = vm.charactersList[0].copy(profile = "Second save")
        save(vm); assertRawOwners(cardFile, listOf("right"))
        assertTrue(cardFile.readText().contains("Second save"))
    }

    @Test fun reusedIdNewRowDoesNotInheritRemovedPayload() {
        val vm = editor(); val added = vm.charactersList[0].copy(name = "New person")
        vm.charactersList.clear(); vm.charactersList.add(added); save(vm)
        assertRawOwners(cardFile, listOf(null))
    }

    @Test fun derivedRepositoryWriteDoesNotBlockNextActualSave() {
        val vm = editor()
        runBlocking {
            val current = app.characterRepository.getById("c")!!
            app.characterRepository.save(current.copy(ragIndexStatus = "COMPLETE", ragIndexDone = 8,
                ragIndexTotal = 8, ragIndexMessage = "Synthetic derived state", ragIndexedAt = 12))
        }
        vm.charactersList[0] = vm.charactersList[0].copy(profile = "Edit after index state")
        save(vm); assertRawOwners(cardFile, listOf("left", "right"))
    }

    @Test fun newerUserContentRejectsStaleSaveWithoutChangingNewFile() {
        val vm = editor()
        val newer = cardFile.readText().replace("Synthetic opening", "Newer opening")
        cardFile.writeText(newer)
        vm.charactersList[0] = vm.charactersList[0].copy(profile = "Stale input")
        var success = false; vm.saveCharacterCard({ success = true })
        drive { success || (!vm.isSaving.value && vm.indexingStatus.value != null) }
        assertFalse(success); assertEquals(newer, cardFile.readText())
    }

    @Test fun coldViewModelRestoresRawDraftThenSavesExistingCard() {
        val first = editor(); first.charactersList[1] = first.charactersList[1].copy(profile = "Cold draft")
        draft(first); first.viewModelScope.cancel()
        val reopened = editor(); assertNotNull(reopened.restoreDraft); reopened.restoreDraft()
        save(reopened); assertRawOwners(cardFile, listOf("left", "right"))
        assertTrue(cardFile.readText().contains("Cold draft"))
    }

    @Test fun sourceDeletedRawDraftCanSaveAsNewWithoutOldFile() {
        val first = editor(); first.charactersList[0] = first.charactersList[0].copy(profile = "Recovered original")
        draft(first); first.viewModelScope.cancel()
        runBlocking { app.characterRepository.delete("c") }; assertFalse(cardFile.exists())
        val reopened = editor(); save(reopened)
        val saved = runBlocking { app.characterRepository.getAll() }.single()
        assertNotEquals("c", saved.id)
        assertRawOwners(File(app.filesDir, "entities/character_cards/${saved.id}.json"), listOf("left", "right"))
        assertEquals("Recovered original", saved.characters.first().profile)
    }

    @Test fun repeatedDraftSaveRebasesRawPayloadPositions() {
        val vm = editor(); vm.charactersList.removeAt(0); draft(vm)
        vm.charactersList[0] = vm.charactersList[0].copy(profile = "Draft saved twice")
        val file = draft(vm)
        val payload = json.parseToJsonElement(file.readText()).jsonObject.getValue("characterPayload").jsonObject
        assertEquals("right", payload.getValue("characters").jsonArray.single().jsonObject
            .getValue("futurePerson").jsonObject.getValue("owner").jsonPrimitive.content)
        assertTrue(file.readText().contains("Draft saved twice"))
    }

    @Test fun actualDialogCommitEditsSelectedSecondDuplicateIdRow() {
        val vm = editor(); val original = vm.charactersList[1]
        vm.updateOpenModalState(CharacterOpenModalState(CharacterOpenModalKind.CHARACTER,
            character = original, characterRowIndex = 1, characterIsNew = false))
        assertTrue(vm.saveDialogCharacter(original.copy(profile = "Selected second")))
        assertEquals("First profile", vm.charactersList[0].profile)
        assertEquals("Selected second", vm.charactersList[1].profile)
        vm.updateOpenModalState(null); vm.charactersList.removeAt(0); save(vm)
        assertRawOwners(cardFile, listOf("right"))
    }

    @Test fun dialogRowCapabilityFollowsOtherRowRemoval() {
        val vm = editor(); val second = vm.charactersList[1]
        vm.updateOpenModalState(CharacterOpenModalState(CharacterOpenModalKind.CHARACTER,
            character = second, characterRowIndex = 1, characterIsNew = false))
        vm.charactersList.removeAt(0)
        assertTrue(vm.saveDialogCharacter(second.copy(profile = "Still the selected row")))
        vm.updateOpenModalState(null); save(vm); assertRawOwners(cardFile, listOf("right"))
    }

    @Test fun explicitNewDialogWithReusedIdAppendsInsteadOfReplacing() {
        val vm = editor(); val newPerson = vm.charactersList[0].copy(name = "Explicit new")
        vm.updateOpenModalState(CharacterOpenModalState(CharacterOpenModalKind.CHARACTER,
            character = newPerson, characterIsNew = true))
        assertTrue(vm.saveDialogCharacter(newPerson)); assertEquals(3, vm.charactersList.size)
        vm.updateOpenModalState(null); save(vm); assertRawOwners(cardFile, listOf("left", "right", null))
    }

    @Test fun coldDraftModalKeepsSelectedDuplicateRowPosition() {
        val first = editor(); val second = first.charactersList[1]
        first.updateOpenModalState(CharacterOpenModalState(CharacterOpenModalKind.CHARACTER,
            character = second, characterRowIndex = 1, characterIsNew = false))
        first.updateOpenModalState(CharacterOpenModalState(CharacterOpenModalKind.CHARACTER,
            character = second.copy(profile = "Unconfirmed second input")))
        draft(first); first.viewModelScope.cancel()
        val reopened = editor(); assertNotNull(reopened.restoreDraft); reopened.restoreDraft()
        val state = reopened.restoredOpenModalState!!
        assertEquals(1, state.characterRowIndex)
        assertTrue(reopened.saveDialogCharacter(state.character!!))
        assertEquals("First profile", reopened.charactersList[0].profile)
        reopened.updateOpenModalState(null); reopened.charactersList.removeAt(0); save(reopened)
        assertRawOwners(cardFile, listOf("right"))
        assertEquals("Unconfirmed second input", reopened.charactersList.single().profile)
    }

    @Test fun emptyUnknownPersonSurvivesOrdinaryMetadataSave() {
        val vm = editor(); vm.greeting += " changed"
        save(vm); assertRawOwners(cardFile, listOf("hidden", "left", "right"))
    }

    @Test fun emptyKnownPlaceholderStillFollowsExistingPruning() {
        val vm = editor(); vm.greeting += " changed"
        save(vm); assertRawOwners(cardFile, listOf("left", "right"))
    }

    @Test fun autoFillDoesNotRebindOpaqueEmptyRowToCreatedPerson() {
        val vm = editor()
        @Suppress("UNCHECKED_CAST")
        val state = vm.javaClass.getDeclaredField("_autoFillState").apply { isAccessible = true }
            .get(vm) as MutableStateFlow<CharacterAutoFillUiState>
        state.value = CharacterAutoFillUiState(draft = CharacterAutoFillDraft(characters = listOf(
            CharacterAutoFillCharacterDraft(name = "Generated", profile = "Synthetic created person"))))
        vm.applyAutoFillDraft(); save(vm)
        assertRawOwners(cardFile, listOf("hidden", null))
        assertEquals("Generated", vm.charactersList.last().name)
    }

    @Test fun rewriteDoesNotRebindOpaqueEmptyRowToCreatedPerson() {
        val vm = editor()
        @Suppress("UNCHECKED_CAST")
        val state = vm.javaClass.getDeclaredField("_rewriteState").apply { isAccessible = true }
            .get(vm) as MutableStateFlow<CharacterRewriteUiState>
        state.value = CharacterRewriteUiState(draft = CharacterRewriteDraft(characters = listOf(
            CharacterRewriteCharacterDraft(name = "Generated", profile = "Synthetic created person"))))
        vm.applyRewriteDraft(); save(vm)
        assertRawOwners(cardFile, listOf("hidden", null))
        assertEquals("Generated", vm.charactersList.last().name)
    }

    @Test fun deletingFormalSourceDoesNotLetOpenEditorRecreateOldIdentity() {
        val vm = editor(); vm.charactersList[0] = vm.charactersList[0].copy(profile = "Still open input")
        runBlocking { app.characterRepository.delete("c") }; assertFalse(cardFile.exists())
        var success = false; vm.saveCharacterCard({ success = true })
        drive { success || (!vm.isSaving.value && vm.indexingStatus.value != null) }
        assertFalse("A retained editor must not silently recreate the deleted formal identity", success)
        assertFalse(cardFile.exists())
        save(vm, asNew = true)
        val saved = runBlocking { app.characterRepository.getAll() }.single()
        assertNotEquals("c", saved.id); assertFalse(cardFile.exists())
        assertRawOwners(File(app.filesDir, "entities/character_cards/${saved.id}.json"), listOf("left", "right"))
        assertEquals("Still open input", saved.characters.first().profile)
    }

    private fun rejectDeletedOriginal(vm: CharacterEditViewModel) {
        runBlocking { app.characterRepository.delete("c") }; assertFalse(cardFile.exists())
        var success = false; vm.saveCharacterCard({ success = true })
        drive { success || (!vm.isSaving.value && vm.indexingStatus.value != null) }
        assertFalse(success); assertFalse(cardFile.exists())
    }

    private fun moveSelectedDraftToNewSlot(vm: CharacterEditViewModel): Pair<File, File> {
        vm.charactersList[0] = vm.charactersList[0].copy(profile = "Moved recovery input")
        val old = draft(vm); rejectDeletedOriginal(vm)
        var done = false; vm.saveDraftAndExit { done = true }; drive { done }
        val moved = File(app.filesDir, "entities/edit_drafts/character_card_new.json")
        assertTrue(moved.isFile)
        assertTrue(moved.readText().contains("Moved recovery input"))
        return old to moved
    }

    @Test fun formalSaveConsumesBothOwnedDraftSlotsAfterSourceDeletion() {
        val vm = editor(); val (old, moved) = moveSelectedDraftToNewSlot(vm)
        save(vm, asNew = true)
        assertFalse("The selected old target draft must not be left as a stale recovery", old.exists())
        assertFalse(moved.exists())
        val saved = runBlocking { app.characterRepository.getAll() }.single()
        assertRawOwners(File(app.filesDir, "entities/character_cards/${saved.id}.json"), listOf("left", "right"))
    }

    @Test fun changedOldDraftSlotIsPreservedDuringNewCopyCleanup() {
        val vm = editor(); val (old, moved) = moveSelectedDraftToNewSlot(vm)
        val newer = old.readText().trimEnd().dropLast(1) + ",\"futureWrapper\":{\"value\":9e+06}}"
        old.writeText(newer)
        save(vm, asNew = true)
        assertEquals("A newer raw draft must not be consumed by an old owner", newer, old.readText())
        assertFalse(moved.exists())
        val saved = runBlocking { app.characterRepository.getAll() }.single()
        assertRawOwners(File(app.filesDir, "entities/character_cards/${saved.id}.json"), listOf("left", "right"))
    }

    @Test fun independentNewDraftBlocksSlotMoveButSurvivesExplicitCopy() {
        val vm = editor(); vm.charactersList[0] = vm.charactersList[0].copy(profile = "Selected input")
        val old = draft(vm); val oldBytes = old.readText(); rejectDeletedOriginal(vm)
        val independent = File(app.filesDir, "entities/edit_drafts/character_card_new.json")
        val independentBytes = """{"id":"character_card_new","entityType":"CHARACTER_CARD","mode":"CREATE","draftSessionId":"independent","characterPayload":{"id":"independent","name":"Independent","greeting":"Synthetic independent draft","createdAt":3,"updatedAt":3},"createdAt":3,"updatedAt":3,"futureWrapper":{"value":7e+05}}"""
        independent.writeText(independentBytes)
        var done = false; vm.saveDraftAndExit { done = true }
        drive { done || (!vm.isSaving.value && vm.indexingStatus.value != null) }
        assertFalse("Moving into another owner's draft slot must be rejected", done)
        assertEquals(independentBytes, independent.readText()); assertEquals(oldBytes, old.readText())
        save(vm, asNew = true)
        assertEquals(independentBytes, independent.readText())
        assertFalse(old.exists())
    }

    @Test fun recoveredNewCopyBecomesCurrentTargetForNextSave() {
        val vm = editor(); rejectDeletedOriginal(vm); save(vm, asNew = true)
        val first = runBlocking { app.characterRepository.getAll() }.single()
        vm.greeting = "Saved again on recovered copy"; save(vm)
        val all = runBlocking { app.characterRepository.getAll() }
        assertEquals("Saving the recovered editor again must update its new identity", 1, all.size)
        assertEquals(first.id, all.single().id); assertEquals("Saved again on recovered copy", all.single().greeting)
        assertFalse(cardFile.exists())
        assertRawOwners(File(app.filesDir, "entities/character_cards/${first.id}.json"), listOf("left", "right"))
    }

    @Test fun revertedDraftCanBeEditedAndSavedAgain() {
        val vm = editor(); val original = vm.charactersList[0]
        vm.charactersList[0] = original.copy(profile = "Temporary edit")
        val file = draft(vm)
        vm.charactersList[0] = original
        var reverted = false; vm.saveDraftAndExit { reverted = true }; drive { reverted }
        assertFalse("Returning to formal content should remove the reverted owned draft", file.exists())
        vm.charactersList[0] = original.copy(profile = "Edit after revert")
        draft(vm); save(vm); assertRawOwners(cardFile, listOf("left", "right"))
        assertTrue(cardFile.readText().contains("Edit after revert"))
    }

    @Test fun sameKnownBodyReplacementKeepsNewRowProvenanceThroughColdDraft() {
        val vm = editor(); val original = vm.charactersList.removeAt(0)
        vm.charactersList.add(0, original.copy())
        val file = draft(vm)
        val payload = json.parseToJsonElement(file.readText()).jsonObject.getValue("characterPayload").jsonObject
        assertNull("A genuinely re-added row must not inherit deleted raw fields",
            payload.getValue("characters").jsonArray.first().jsonObject["futurePerson"])
        vm.viewModelScope.cancel()
        val reopened = editor(); assertNotNull("DTO equality does not make an origin-changing draft redundant", reopened.restoreDraft)
        reopened.restoreDraft(); save(reopened)
        assertRawOwners(cardFile, listOf(null, "right"))
    }

    @Test fun rawOnlyDraftDifferenceIsNotDiscardedAsRedundant() {
        val vm = editor(); vm.charactersList[0] = vm.charactersList[0].copy(profile = "Temporary edit")
        val file = draft(vm); vm.viewModelScope.cancel()
        val wrapper = json.parseToJsonElement(file.readText()).jsonObject
        val payload = wrapper.getValue("characterPayload").jsonObject
        val people = payload.getValue("characters").jsonArray.toMutableList()
        val first = people[0].jsonObject.toMutableMap()
        first["profile"] = JsonPrimitive("First profile"); first.remove("futurePerson")
        people[0] = JsonObject(first)
        val changedPayload = JsonObject(payload + ("characters" to JsonArray(people)))
        val changed = JsonObject(wrapper + ("characterPayload" to changedPayload)).toString()
        file.writeText(changed)
        val reopened = editor()
        assertNotNull("A raw payload difference must not be deleted merely because the DTO matches", reopened.restoreDraft)
        assertEquals(changed, file.readText())
        reopened.restoreDraft(); save(reopened)
        assertRawOwners(cardFile, listOf(null, "right"))
    }

    @Test fun managementDiscardOfMovedDraftRetiresOnlyOwnedPredecessor() {
        val vm = editor(); val (old, moved) = moveSelectedDraftToNewSlot(vm)
        val selected = runBlocking { app.editorDraftRepository.getById("character_card_new") }!!
        assertTrue(runBlocking { app.editorDraftRepository.deleteIfUnchanged(selected) })
        drive { vm.draftReady && !old.exists() }
        assertFalse(moved.exists()); assertFalse(cardFile.exists())
        assertTrue(vm.charactersList.isEmpty())
    }

    @Test fun trulyEquivalentRawDraftStillAutoCleansAndAllowsNextEdit() {
        val vm = editor(); vm.charactersList[0] = vm.charactersList[0].copy(profile = "Temporary edit")
        val file = draft(vm); vm.viewModelScope.cancel()
        val wrapper = json.parseToJsonElement(file.readText()).jsonObject
        val payload = wrapper.getValue("characterPayload").jsonObject
        val people = payload.getValue("characters").jsonArray.toMutableList()
        people[0] = JsonObject(people[0].jsonObject + ("profile" to JsonPrimitive("First profile")))
        file.writeText(JsonObject(wrapper + ("characterPayload" to JsonObject(payload + ("characters" to JsonArray(people))))).toString())
        val reopened = editor(); assertNull(reopened.restoreDraft); assertFalse(file.exists())
        reopened.charactersList[0] = reopened.charactersList[0].copy(profile = "Valid next edit")
        draft(reopened); save(reopened); assertRawOwners(cardFile, listOf("left", "right"))
    }

    @Test fun opaqueWrapperIsKeptUntilExplicitDiscard() {
        val vm = editor(); vm.charactersList[0] = vm.charactersList[0].copy(profile = "Temporary edit")
        val file = draft(vm); vm.viewModelScope.cancel()
        val wrapper = json.parseToJsonElement(file.readText()).jsonObject
        val payload = wrapper.getValue("characterPayload").jsonObject
        val people = payload.getValue("characters").jsonArray.toMutableList()
        people[0] = JsonObject(people[0].jsonObject + ("profile" to JsonPrimitive("First profile")))
        val changed = JsonObject(wrapper + mapOf(
            "characterPayload" to JsonObject(payload + ("characters" to JsonArray(people))),
            "futureWrapper" to JsonObject(mapOf("opaque" to JsonPrimitive("preserve")))))
        file.writeText(changed.toString())
        val reopened = editor(); assertNotNull(reopened.restoreDraft); reopened.restoreDraft()
        draft(reopened)
        assertEquals("preserve", json.parseToJsonElement(file.readText()).jsonObject
            .getValue("futureWrapper").jsonObject.getValue("opaque").jsonPrimitive.content)
        var discarded = false; reopened.discardDraft { discarded = true }; drive { discarded }
        assertFalse(file.exists()); assertRawOwners(cardFile, listOf("left", "right"))
    }
}
