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
class R07CharacterSaveEntryHostTest {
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
        cardFile.parentFile!!.mkdirs(); cardFile.writeText(input)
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

    private fun save(vm: CharacterEditViewModel) {
        assertTrue("Synthetic final input must be valid: ${vm.validateForSave()}", vm.validateForSave().isEmpty())
        var success = false
        vm.saveCharacterCard(onSuccess = { success = true })
        drive { success || (!vm.isSaving.value && vm.indexingStatus.value?.startsWith("角色卡保存失败") == true) }
        assertTrue("Actual legal Save handler must succeed; status=${vm.indexingStatus.value}", success)
    }

    private fun assertRawOwners(file: File, expected: List<String>) {
        val saved = json.parseToJsonElement(file.readText()).jsonObject
        val owners = saved.getValue("characters").jsonArray.map {
            it.jsonObject["futurePerson"]?.jsonObject?.get("owner")?.jsonPrimitive?.content
        }
        assertEquals("Original row ownership must survive actual save", expected, owners)
        assertNotNull("Unmodeled root payload must survive", saved["futureRoot"])
        assertTrue("Unchanged raw numeric token must survive", file.readText().contains("2e+05"))
    }

    @Test fun uniquePersonSaveKeepsBothOwnersAndRootData() {
        val vm = editor(); assertEquals(listOf("repeat", "other"), vm.charactersList.map { it.id })
        vm.charactersList[0] = vm.charactersList[0].copy(profile = "Edited profile")
        save(vm)
        assertRawOwners(cardFile, listOf("left", "right"))
        assertEquals("Edited profile", json.parseToJsonElement(cardFile.readText()).jsonObject
            .getValue("characters").jsonArray[0].jsonObject.getValue("profile").jsonPrimitive.content)
    }

    @Test fun duplicatePersonEditThenDeletePreservesTheSurvivingOriginalOwner() {
        val vm = editor(); assertEquals(2, vm.charactersList.size)
        // Same replacement performed by the existing person-dialog onSave callback.
        val updated = vm.charactersList[0].copy(name = "Second", profile = "Second profile")
        val index = vm.charactersList.indexOfFirst { it.id == updated.id }
        assertEquals(0, index); vm.charactersList[index] = updated
        // Existing row delete confirmation uses the selected list index.
        vm.charactersList.removeAt(1)
        save(vm)
        assertRawOwners(cardFile, listOf("left"))
    }

    @Test fun draftSaveRetainsOriginalRootAndPersonPayload() {
        val vm = editor(); vm.charactersList[0] = vm.charactersList[0].copy(profile = "Draft profile")
        var done = false
        vm.saveDraftAndExit { done = true }; drive { done }
        val file = File(app.filesDir, "entities/edit_drafts/character_card_c.json")
        assertTrue("Actual Save draft and exit must publish a durable draft", file.isFile)
        val payload = json.parseToJsonElement(file.readText()).jsonObject.getValue("characterPayload").jsonObject
        assertNotNull("Durable draft must retain the unmodeled root payload", payload["futureRoot"])
        assertEquals(listOf("left", "right"), payload.getValue("characters").jsonArray.map {
            it.jsonObject["futurePerson"]?.jsonObject?.get("owner")?.jsonPrimitive?.content
        })
        assertTrue(file.readText().contains("2e+05"))
        assertEquals("Draft profile", payload.getValue("characters").jsonArray[0].jsonObject.getValue("profile").jsonPrimitive.content)
        // Cold restore/save-as-new is a separate obligation; this test stops at durable payload.
    }
}
