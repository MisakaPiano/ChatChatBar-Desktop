package com.example.chatbar.validation

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import com.example.chatbar.ChatBarApp
import com.example.chatbar.MainNavigation
import com.example.chatbar.data.local.entity.*
import com.example.chatbar.ui.kit.ChatBarTheme
import java.io.File
import java.util.Collections
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/** Actual Nav3 Home -> Chat -> character editor -> Chat. Synthetic host UI, no device/API. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],qualifiers="w411dp-h891dp",application=Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RepositoryRefreshNavigationHostUiTest {
    @get:Rule val rule=createAndroidComposeRule<ComponentActivity>()
    private lateinit var app:ChatBarApp
    private var previousHandler:Thread.UncaughtExceptionHandler?=null
    private val uncaught=Collections.synchronizedList(mutableListOf<Throwable>())
    private val proof get()=File("build/origin-safety-evidence").also{it.mkdirs()}
    private fun note(s:String){File(proof,"REFRESH_NAV.events").appendText(s+"\n")}
    private fun awaitState(condition:()->Boolean){
        try {rule.waitUntil(20_000){Shadows.shadowOf(Looper.getMainLooper()).idle();condition()}}
        catch(failure:Throwable){
            runCatching{hierarchy("await-timeout")}
            runCatching{File(proof,"REFRESH_NAV_TIMEOUT_STATE.json").writeText(buildJsonObject{
                put("sessionIds",app.chatRepository.sessions.value.joinToString{it.id})
                put("stack",failure.stackTraceToString())
            }.toString())}
            throw failure
        }
    }
    private fun hierarchy(label:String){File(proof,"REFRESH_NAV_$label.txt").writeText(rule.onRoot(useUnmergedTree=true).printToString())}
    @Before fun setup(){
        val base=ApplicationProvider.getApplicationContext<Application>()
        app=ChatBarApp()
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext",Context::class.java).apply{isAccessible=true}.invoke(app,base)
        ChatBarApp::class.java.getDeclaredField("instance").apply{isAccessible=true}.set(null,app)
        rule.runOnUiThread{ChatBarApp::class.java.getDeclaredMethod("initializeDependencies").apply{isAccessible=true}.invoke(app)}
        previousHandler=Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler{_,failure->uncaught.add(failure);File(proof,"REFRESH_NAV_UNCAUGHT.txt").appendText(failure.stackTraceToString()+"\n")}
        app.presetCatalogService.javaClass.getDeclaredField("initialized").apply{isAccessible=true}.setBoolean(app.presetCatalogService,true)
        runBlocking {
            app.settingsRepository.saveAppSettings(AppSettings(defaultModelId="offline-model",momentsEnabled=false))
            app.jsonFileStorage.saveEntity("model_configs","offline-model",ModelConfig("offline-model","Synthetic offline","https://synthetic.invalid/v1","","offline-model",createdAt=1),ModelConfig.serializer())
            app.characterRepository.save(CharacterCard("good","Synthetic card",greeting="Synthetic greeting",editMode=CharacterEditMode.STRUCTURED,characters=listOf(CharacterInfo("person","Synthetic person",appearance="Retain synthetic appearance",enabled=false)),createdAt=1,updatedAt=1))
            app.characterRepository.save(CharacterCard("bad","Synthetic unreadable sibling",greeting="Retain sibling",createdAt=1,updatedAt=1))
            app.characterRepository.getAll();app.worldBookRepository.getAll()
            app.jsonFileStorage.saveEntity("chat_sessions","s",ChatSession.create("good","Synthetic session").copy(id="s",modelId="offline-model"),ChatSession.serializer())
            app.jsonFileStorage.saveEntity("chat_messages","s_m",ChatMessage("m","s",MessageRole.ASSISTANT,"Retain synthetic message",sourceTurnId="turn",sourceTurnOrder=0,timelineTurn=0,createdAt=1,updatedAt=1),ChatMessage.serializer())
            app.chatRepository.initialize();app.chatRepository.updateSessionDraft("s","Retain unsent draft")
        }
        note("fixture-ready;actual-MainNavigation;no-api-or-device")
    }
    @After fun stop(){
        try {
            rule.runOnUiThread{rule.activity.viewModelStore.clear()}
            if(::app.isInitialized){app.applicationScope.cancel();runCatching{app.voicePlaybackController.stop()}}
            assertTrue("Uncaught failure: "+synchronized(uncaught){uncaught.joinToString("\n"){it.stackTraceToString()}},uncaught.isEmpty())
        }finally{Thread.setDefaultUncaughtExceptionHandler(previousHandler)}
    }
    @Test fun actualChatToCharacterSaveReturnsWithItsSeparateRefreshWarning(){
        val messages=File(app.filesDir,"entities/chat_messages/s_m.json").readBytes()
        val sibling=File(app.filesDir,"entities/character_cards/bad.json")
        rule.setContent{ChatBarTheme{MainNavigation(tutorialCompleted=true)}}
        awaitState{rule.onAllNodesWithText("Synthetic session").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithText("Synthetic session").performClick()
        awaitState{rule.onAllNodesWithContentDescription("会话人物，已启用 0/1").fetchSemanticsNodes().isNotEmpty()}
        note("actual-chat-visible")
        rule.onNodeWithContentDescription("会话人物，已启用 0/1").performClick()
        rule.onNodeWithContentDescription("Synthetic person已在角色卡中关闭，点击编辑角色卡").performClick()
        awaitState{rule.onAllNodesWithText("编辑角色卡").fetchSemanticsNodes().isNotEmpty()}
        rule.onNode(hasSetTextAction() and hasText("Synthetic card")).performTextReplacement("Synthetic renamed card")
        sibling.writeText("{synthetic-invalid")
        val corrupt=sibling.readBytes()
        hierarchy("before-save")
        rule.onNodeWithContentDescription("保存",substring=true).performClick()
        awaitState{rule.onAllNodesWithContentDescription("会话人物，已启用 0/1").fetchSemanticsNodes().isNotEmpty() && rule.onAllNodesWithText("编辑角色卡").fetchSemanticsNodes().isEmpty()}
        val stored=runBlocking{app.characterRepository.getById("good",requireReadable=true)}!!
        val warning=runBlocking{app.characterRepository.refreshWarning.first()}
        hierarchy("returned-chat")
        File(proof,"REFRESH_NAV_RESULT.json").writeText(buildJsonObject{
            put("actualChatRestored",true);put("savedName",stored.name);put("warning",warning?.let(::JsonPrimitive)?:JsonNull)
            put("warningVisible",rule.onAllNodesWithText("角色卡变更已保存",substring=true).fetchSemanticsNodes().isNotEmpty())
            put("siblingBytesRetained",corrupt.contentEquals(sibling.readBytes()))
        }.toString())
        assertEquals("Synthetic renamed card",stored.name);assertEquals("Synthetic greeting",stored.greeting)
        assertEquals("Retain synthetic appearance",stored.characters.single().appearance);assertFalse(stored.characters.single().enabled)
        assertFalse(warning.isNullOrBlank());assertArrayEquals(corrupt,sibling.readBytes())
        assertArrayEquals(messages,File(app.filesDir,"entities/chat_messages/s_m.json").readBytes())
        assertEquals("Retain unsent draft",runBlocking{app.chatRepository.getSessionDraft("s")})
        rule.onNodeWithText("角色卡变更已保存",substring=true).assertIsDisplayed()
        note("assertions-complete")
    }
    @Test fun actualHealthyRetryClearsTheWarningWithoutChangingTheChatDraft(){
        val sibling=File(app.filesDir,"entities/character_cards/bad.json")
        val original=sibling.readBytes()
        val messages=File(app.filesDir,"entities/chat_messages/s_m.json").readBytes()
        actualChatToCharacterSaveReturnsWithItsSeparateRefreshWarning()
        sibling.writeBytes(original)
        // Repairing a file alone cannot clear the warning without a complete read.
        rule.onNodeWithText("角色卡变更已保存",substring=true).assertIsDisplayed()
        rule.onNodeWithContentDescription("会话人物，已启用 0/1").performClick()
        rule.onNodeWithContentDescription("Synthetic person已在角色卡中关闭，点击编辑角色卡").performClick()
        awaitState{rule.onAllNodesWithText("编辑角色卡").fetchSemanticsNodes().isNotEmpty()}
        rule.onNode(hasSetTextAction() and hasText("Synthetic renamed card")).performTextReplacement("Healthy retry card")
        rule.onNodeWithContentDescription("保存",substring=true).performClick()
        awaitState{rule.onAllNodesWithContentDescription("会话人物，已启用 0/1").fetchSemanticsNodes().isNotEmpty() && rule.onAllNodesWithText("编辑角色卡").fetchSemanticsNodes().isEmpty() && rule.onAllNodesWithText("角色卡变更已保存",substring=true).fetchSemanticsNodes().isEmpty()}
        val stored=runBlocking{app.characterRepository.getById("good",requireReadable=true)}!!
        assertEquals("Healthy retry card",stored.name);assertEquals("Synthetic greeting",stored.greeting)
        assertEquals("Retain synthetic appearance",stored.characters.single().appearance);assertFalse(stored.characters.single().enabled)
        assertNull(runBlocking{app.characterRepository.refreshWarning.first()})
        assertArrayEquals(original,sibling.readBytes())
        assertArrayEquals(messages,File(app.filesDir,"entities/chat_messages/s_m.json").readBytes())
        assertEquals("Retain unsent draft",runBlocking{app.chatRepository.getSessionDraft("s")})
        rule.onNodeWithContentDescription("会话人物，已启用 0/1").assertIsDisplayed()
        rule.onNodeWithText("角色卡变更已保存",substring=true).assertDoesNotExist()
        hierarchy("healthy-chat")
        File(proof,"REFRESH_NAV_HEALTHY_RETRY.json").writeText(buildJsonObject{
            put("warningClearedAfterCompleteSave",true);put("actualChatRestored",true);put("savedName",stored.name)
            put("originalSiblingAndMessagesRetained",true);put("draftRetained",true)
        }.toString())
    }

}
