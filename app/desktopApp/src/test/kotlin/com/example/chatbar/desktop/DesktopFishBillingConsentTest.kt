@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
package com.example.chatbar.desktop

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.coroutines.CoroutineContext
import kotlin.test.*
import kotlinx.coroutines.*

class DesktopFishBillingConsentTest {
    private val edt = object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) = SwingUtilities.invokeLater(block)
    }
    private fun ImageComposeScene.nodes(): List<SemanticsNode> {
        fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)
        return semanticsOwners.flatMap { walk(it.rootSemanticsNode) }
    }
    private fun SemanticsNode.label(text: String): Boolean =
        config.getOrNull(SemanticsProperties.ContentDescription)?.contains(text) == true ||
            config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
    private suspend fun ImageComposeScene.until(condition: () -> Boolean) = withTimeout(8_000) {
        while (true) {
            render(System.nanoTime()).close(); yield(); delay(10)
            if (condition()) break
        }
    }
    private suspend fun ImageComposeScene.click(text: String) {
        until { nodes().any { it.label(text) && it.config.contains(SemanticsActions.OnClick) } }
        val node = nodes().first { it.label(text) && it.config.contains(SemanticsActions.OnClick) }
        assertFalse(node.config.contains(SemanticsProperties.Disabled))
        assertTrue(node.config[SemanticsActions.OnClick].action!!.invoke())
    }
    private fun ImageComposeScene.shot(name: String) {
        val directory = System.getenv("CCB_FISH_REVIEW_DIR") ?: return
        val file = Path.of(directory, "$name.png")
        Files.createDirectories(file.parent)
        render().use { image -> image.encodeToData()!!.use { Files.write(file, it.bytes) } }
    }
    private suspend fun paidDialog(segment: Int?) {
        DesktopChatVoiceRuntimeTest.Fixture().use { f ->
            f.seed(); f.settings.updateAppSettings { it.copy(fishAudioTtsModelId = "s3-pro") }; f.enqueue()
            val card = assertNotNull(f.characters.getById("card"))
            val scene = ImageComposeScene(800, 900, coroutineContext = edt) {
                Column { DesktopVoiceGenerationDialog(f.runtime, f.message,
                    DesktopPrimaryChatState(selectedSession = f.session, selectedCharacter = card), segment) {} }
            }
            try {
                scene.until { scene.nodes().any { it.label("授权并开始生成") } }
                val disclosed = scene.nodes().any { it.label("本次合成模型：s3-pro · 付费") }
                assertEquals(0, f.server.requestCount)
                scene.shot(if (segment == null) "paid-whole" else "paid-segment")
                scene.click("授权并开始生成")
                scene.until { f.repo.voices.value.isNotEmpty() }
                val wire = assertNotNull(withContext(Dispatchers.IO) { f.server.takeRequest(1, TimeUnit.SECONDS) })
                println("FISH_BILLING|${if (segment == null) "whole" else "segment"}|disclosed=$disclosed|model=${wire.getHeader("model")}|requests=${f.server.requestCount}")
                assertEquals("s3-pro", wire.getHeader("model"))
                assertTrue(disclosed, "Paid wire model must be disclosed by its actual confirmation")
                assertEquals("s3-pro", f.repo.voices.value.single().fishModelId)
            } finally { scene.close() }
        }
    }
    @Test fun `whole reply confirmation discloses the paid model actually sent`() = runBlocking(edt) { paidDialog(null) }
    @Test fun `single segment confirmation discloses the paid model actually sent`() = runBlocking(edt) { paidDialog(0) }

    private suspend fun paidRecording(action: String) {
        DesktopChatVoiceRuntimeTest.Fixture().use { f ->
            f.seed(); f.enqueue(); f.done(f.runtime.generate(f.message, "alice"))
            val previous = f.repo.voices.value.single()
            assertEquals("s3-pro-free", previous.fishModelId)
            f.server.takeRequest(1, TimeUnit.SECONDS)
            f.settings.updateAppSettings { it.copy(fishAudioTtsModelId = "s3-pro") }
            val card = assertNotNull(f.characters.getById("card"))
            val placements = f.repo.placementsForMessage(f.message)
            val scene = ImageComposeScene(900, 900, coroutineContext = edt) {
                Column { DesktopVoiceRows(f.runtime, f.message, placements,
                    DesktopPrimaryChatState(selectedSession = f.session, selectedCharacter = card)) }
            }
            try {
                scene.click("录音操作 · Alice"); scene.click(action)
                scene.until { scene.nodes().any { it.label("确认生成") } }
                val disclosed = scene.nodes().any { it.label("本次合成模型：s3-pro · 付费") }
                val oldSnapshot = scene.nodes().any { node -> node.config.getOrNull(SemanticsProperties.Text)
                    ?.any { it.text.contains("s3-pro-free") } == true }
                assertTrue(oldSnapshot)
                assertEquals(1, f.server.requestCount)
                scene.shot(if (action == "再生成") "paid-additional" else "paid-replacement")
                f.enqueue(); scene.click("确认生成")
                scene.until { f.repo.voices.value.any { it.fishModelId == "s3-pro" } }
                val wire = assertNotNull(withContext(Dispatchers.IO) { f.server.takeRequest(1, TimeUnit.SECONDS) })
                println("FISH_BILLING|${if (action == "再生成") "additional" else "replacement"}|disclosed=$disclosed|model=${wire.getHeader("model")}|requests=${f.server.requestCount - 1}")
                assertEquals("s3-pro", wire.getHeader("model")); assertTrue(disclosed)
            } finally { scene.close() }
        }
    }
    @Test fun `additional recording discloses new paid model separately from old free snapshot`() = runBlocking(edt) { paidRecording("再生成") }
    @Test fun `replacement discloses new paid model separately from old free snapshot`() = runBlocking(edt) { paidRecording("编辑替换") }

    @Test fun `changed model after confirmation opens cannot send an undisclosed paid request`() = runBlocking(edt) {
        DesktopChatVoiceRuntimeTest.Fixture().use { f ->
            f.seed(); f.enqueue()
            val card = assertNotNull(f.characters.getById("card"))
            val scene = ImageComposeScene(800, 900, coroutineContext = edt) {
                Column { DesktopVoiceGenerationDialog(f.runtime, f.message,
                    DesktopPrimaryChatState(selectedSession = f.session, selectedCharacter = card), null) {} }
            }
            try {
                scene.until { scene.nodes().any { it.label("授权并开始生成") } }
                f.settings.updateAppSettings { it.copy(fishAudioTtsModelId = "s3-pro") }
                scene.click("授权并开始生成")
                scene.until { f.runtime.notice.value != null || f.repo.voices.value.isNotEmpty() }
                println("FISH_BILLING|changed-confirmation|requests=${f.server.requestCount}")
                assertEquals(0, f.server.requestCount)
                assertNotNull(f.runtime.notice.value); assertTrue(f.repo.voices.value.isEmpty())
            } finally { scene.close() }
        }
    }
}
