@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
package com.example.chatbar.desktop

import androidx.compose.runtime.*
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import com.example.chatbar.data.local.entity.*
import com.example.chatbar.desktop.security.InMemoryDesktopSecretStore
import kotlinx.coroutines.*
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.SwingUtilities
import kotlin.coroutines.CoroutineContext
import kotlin.test.*

class DesktopSessionMetadataSearchTest {
    private suspend fun fixture(block: suspend (DesktopAppContainer, CharacterCard) -> Unit) {
        val parent = Files.createTempDirectory("desktop-session-text-search-")
        val app = DesktopAppContainer(DesktopDataRootResolution.Resolved(parent.resolve("data"),
            DesktopDataRootProvenance.CLI_OVERRIDE, parent.resolve("bootstrap.json")),
            secretStoreFactory = { InMemoryDesktopSecretStore() }, bundledAssets = {
                check(it == "presets/manifest.json"); """{"entries":[]}""".toByteArray()
            })
        try {
            val card = CharacterCard.create("Visible source card").copy(creator = "Visible creator", tags = listOf("Visible tag"))
            app.characterRepository.save(card)
            for (id in listOf("s", "other")) app.chatRepository.createSession(
                ChatSession(id, card.id, "Title $id", createdAt = 1, updatedAt = 1))
            block(app, card)
        } finally {
            app.close()
            check(parent.toAbsolutePath().normalize().parent == Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize())
            parent.toFile().deleteRecursively()
        }
    }
    private fun reader(app: DesktopAppContainer) = DesktopSessionMetadataSearch(app.chatRepository,
        app.characterRepository, app.settingsRepository)
    private fun bytes(root: Path): Map<String, String> = Files.walk(root).use { paths ->
        paths.filter { Files.isRegularFile(it) }.toList().associate {
            root.relativize(it).toString() to java.security.MessageDigest.getInstance("SHA-256")
                .digest(Files.readAllBytes(it)).joinToString("") { b -> "%02x".format(b) }
        }
    }
    @Test fun `visible metadata allowlist searches effective players and configuration without writing defaults`() = runBlocking {
        fixture { app, card ->
            val s = assertNotNull(app.chatRepository.getSession("s"))
            app.chatRepository.updateSession(s.copy(playerName = "Local player", playerSetting = "Local persona",
                replyLanguage = "Synthetic language", roleplayStyle = "Synthetic style", supplementarySetting = "Synthetic setting",
                voiceLanguage = "Synthetic voice", imagePromptPreference = "Synthetic image"))
            val search = reader(app)
            val beforeMissing = bytes(app.appDataRoot)
            assertEquals(2L, search.search("visible", null).totalMatches)
            assertEquals(beforeMissing, bytes(app.appDataRoot), "MISSING_PLAYER_SETTING_MUST_NOT_BE_MATERIALIZED")
            app.settingsRepository.savePlayerSetting(PlayerSetting(playerName = "Global player", globalPersona = "Global persona"))
            val before = bytes(app.appDataRoot)
            for ((query, label) in listOf("source card" to "来源角色卡", "creator" to "角色卡作者", "tag" to "角色卡标签",
                "Local player" to "玩家显示名", "Local persona" to "会话玩家设定", "language" to "回复语言",
                "style" to "扮演风格", "setting" to "补充设定", "voice" to "语音语言", "image" to "会话图片要求")) {
                assertTrue(search.search(query, "s").hits.single().fields.any { it.label == label }, query)
            }
            assertEquals(listOf("other"), search.search("Global persona", null).hits.map { it.sessionId })
            assertEquals(listOf("other"), search.search("Global player", null).hits.map { it.sessionId })
            assertEquals(0L, search.search("Local player", "other").totalMatches)
            assertEquals(before, bytes(app.appDataRoot))
            assertEquals(card.id, s.characterCardId)
        }
    }
    @Test fun `metadata never traverses credentials opaque fields paths memory or saved message bodies`() = runBlocking {
        fixture { app, card ->
            val marker = "PrivateNeedle42"
            app.characterRepository.save(card.copy(extensions = """{"key":"$marker"}""", systemPrompt = marker,
                avatar = "images/$marker.png", sourcePresetKey = marker))
            val s = assertNotNull(app.chatRepository.getSession("s"))
            app.chatRepository.updateSession(s.copy(modelId = marker, longTermMemory = marker, lastMessagePreview = marker,
                chatBackground = "images/$marker.png"))
            app.jsonFileStorage.saveEntity("chat_messages", "s_m", ChatMessage("m", "s", MessageRole.USER, marker,
                createdAt = 1, updatedAt = 1), ChatMessage.serializer())
            // Invalid credential-bearing global settings must not even be decoded by metadata search.
            val settingsDir = app.appDataRoot.resolve("entities")
            Files.createDirectories(settingsDir)
            Files.writeString(settingsDir.resolve("app_settings.json"), "invalid private $marker")
            val before = bytes(app.appDataRoot)
            assertEquals(0L, reader(app).search(marker, null).totalMatches)
            assertEquals(2L, reader(app).search("Visible source card", null).totalMatches)
            assertEquals(before, bytes(app.appDataRoot))
        }
    }
    @Test fun `broken card stays incomplete and broken player singleton never reports a complete result`() = runBlocking {
        fixture { app, card ->
            val other = assertNotNull(app.chatRepository.getSession("other"))
            val healthy = CharacterCard.create("Healthy unique card")
            app.characterRepository.save(healthy)
            app.chatRepository.updateSession(other.copy(characterCardId = healthy.id))
            Files.writeString(app.appDataRoot.resolve("entities/character_cards/${card.id}.json"), "invalid card JSON")
            val before = bytes(app.appDataRoot)
            val result = reader(app).search("card", null)
            assertEquals(listOf("other"), result.hits.map { it.sessionId })
            assertEquals(listOf("Title s"), result.failedSessionTitles)
            assertEquals(before, bytes(app.appDataRoot))
            app.settingsRepository.savePlayerSetting(PlayerSetting(playerName = "test"))
            val candidates = Files.walk(app.appDataRoot).use { it.filter { p -> p.fileName.toString() == "player_setting.json" }.toList() }
            assertEquals(1, candidates.size)
            Files.writeString(candidates.single(), "bad player JSON")
            assertTrue(runCatching { reader(app).search("card", null) }.isFailure)
        }
    }
    @Test fun `changed metadata hit does not open a session and closed query cannot defer settings navigation`() = runBlocking {
        fixture { app, card ->
            val c = app.primaryChatController
            c.refresh(); c.selectSession("s")
            val search = c.sessionTextSearch
            search.open("s", allSessions = true); search.editQuery("Visible source"); search.submit()
            withTimeout(5_000) { while (search.state.value.result == null) delay(10) }
            val hit = search.state.value.result!!.hits.single { it.sessionId == "other" }
            app.characterRepository.save(card.copy(name = "Changed card"))
            search.navigate(hit, c::openSavedBodySearchResult)
            withTimeout(5_000) { while (search.state.value.navigating) delay(10) }
            assertEquals("s", c.state.value.selectedSession?.id)
            assertEquals("结果已变化，请重新搜索", search.state.value.error)
            search.editQuery("Changed card"); search.submit()
            withTimeout(5_000) { while (search.state.value.result == null) delay(10) }
            c.editSessionSettings { it.copy(supplementarySetting = "unsaved") }
            search.navigate(search.state.value.result!!.hits.single { it.sessionId == "other" }, c::openSavedBodySearchResult)
            withTimeout(5_000) { while (search.state.value.navigating) delay(10) }
            search.close(); c.resolveSessionSettingsLeave(save = false)
            assertEquals("s", c.state.value.selectedSession?.id)
            assertNull(c.state.value.messageRevealRequest)
        }
    }
    @Test fun `body and metadata snippets retain complete emoji at both truncation boundaries`() = runBlocking {
        fixture { app, _ ->
            val text = "a".repeat(49) + "😀" + "b".repeat(13) + "😀" + "b".repeat(34) +
                "needle" + "c".repeat(99) + "😀" + "suffix"
            app.jsonFileStorage.saveEntity("chat_messages", "s_emoji", ChatMessage("emoji", "s", MessageRole.USER,
                text, createdAt = 1, updatedAt = 1), ChatMessage.serializer())
            app.chatRepository.updateSession(assertNotNull(app.chatRepository.getSession("s")).copy(playerSetting = text))
            val body = DesktopChatBodySearch(app.chatRepository).search("needle", "s").hits.single().excerpt
            val metadata = reader(app).search("needle", "s").hits.single().fields.single().excerpt
            assertEquals(listOf(true, true), listOf(body, metadata).map {
                it.startsWith("…😀") && it.endsWith("😀…") && it.contains("needle") &&
                    it == String(it.toByteArray(Charsets.UTF_8), Charsets.UTF_8)
            }, "SEARCH_SNIPPETS_MUST_NOT_SPLIT_EMOJI")
        }
    }

    private val edt = object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) = SwingUtilities.invokeLater(block)
    }
    private fun nodes(scene: ImageComposeScene): List<SemanticsNode> {
        fun walk(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap(::walk)
        return scene.semanticsOwners.flatMap { walk(it.rootSemanticsNode) }
    }
    private fun SemanticsNode.label(text: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
    private suspend fun until(scene: ImageComposeScene, condition: () -> Boolean) = withTimeout(12_000) {
        while (!condition()) { scene.render(System.nanoTime()).close(); delay(20) }
        repeat(12) { scene.render(System.nanoTime()).close(); delay(20) }
    }
    private fun click(scene: ImageComposeScene, label: String) {
        assertTrue(nodes(scene).first { it.label(label) && it.config.contains(SemanticsActions.OnClick) }
            .config[SemanticsActions.OnClick].action!!.invoke())
    }
    @Test fun `actual metadata search entry shows matched field and opens only the corresponding session`() = runBlocking(edt) {
        fixture { app, _ ->
            val c = app.primaryChatController
            app.chatRepository.updateSession(assertNotNull(app.chatRepository.getSession("other")).copy(playerSetting = "Unique visible persona"))
            c.refresh(); c.selectSession("s")
            c.editComposer("Unsent metadata draft"); c.persistComposer(); c.flushComposerForSnapshot()
            val scene = ImageComposeScene(1380, 900, coroutineContext = edt) {
                DesktopPrimaryChatPanel(c, DesktopShellSize.WIDE, remember { DesktopComposerLayoutState() })
            }
            try {
                repeat(15) { scene.render(System.nanoTime()).close(); delay(20) }
                click(scene, "搜索会话资料")
                until(scene) { nodes(scene).any { it.config.getOrNull(SemanticsProperties.TestTag) == "desktop-session-text-search" } }
                val root = nodes(scene).single { it.config.getOrNull(SemanticsProperties.TestTag) == "desktop-session-text-search" }
                fun children(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap(::children)
                assertTrue(children(root).single { it.config.contains(SemanticsActions.SetText) }
                    .config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("Unique visible persona")))
                repeat(5) { scene.render(System.nanoTime()).close(); delay(20) }
                click(scene, "搜索资料")
                until(scene) { c.sessionTextSearch.state.value.result != null }
                assertEquals(1L, c.sessionTextSearch.state.value.result!!.totalMatches)
                until(scene) { nodes(scene).any { it.label("会话玩家设定：Unique visible persona") } }
                click(scene, "打开会话")
                until(scene) { !c.sessionTextSearch.state.value.open }
                assertEquals("other", c.state.value.selectedSession?.id)
                assertNull(c.state.value.messageRevealRequest)
                assertEquals("Unsent metadata draft", app.chatRepository.getSessionDraft("s"))
            } finally { scene.close() }
        }
    }
}
