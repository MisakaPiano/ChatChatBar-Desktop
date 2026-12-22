@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
package com.example.chatbar.desktop

import androidx.compose.runtime.*
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.*
import com.example.chatbar.data.repository.ChatRepository
import com.example.chatbar.desktop.security.InMemoryDesktopSecretStore
import kotlinx.coroutines.*
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.SwingUtilities
import kotlin.coroutines.CoroutineContext
import kotlin.test.*

class DesktopChatBodySearchTest {
    private suspend fun fixture(block: suspend (DesktopAppContainer) -> Unit) {
        val parent = Files.createTempDirectory("desktop-body-search-")
        val app = DesktopAppContainer(DesktopDataRootResolution.Resolved(parent.resolve("data"),
            DesktopDataRootProvenance.CLI_OVERRIDE, parent.resolve("bootstrap.json")),
            secretStoreFactory = { InMemoryDesktopSecretStore() }, bundledAssets = { path ->
                check(path == "presets/manifest.json"); """{"entries":[]}""".toByteArray()
            })
        try {
            val card = CharacterCard.create("Synthetic search card")
            app.characterRepository.save(card)
            for (id in listOf("s", "s_child", "other")) app.chatRepository.createSession(
                ChatSession(id, card.id, "Title $id", createdAt = 1, updatedAt = 1))
            block(app)
        } finally {
            app.close()
            check(parent.toAbsolutePath().normalize().parent == Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize())
            parent.toFile().deleteRecursively()
        }
    }
    private suspend fun save(app: DesktopAppContainer, id: String, session: String, text: String,
        role: MessageRole = MessageRole.ASSISTANT, order: Long = 1) {
        app.jsonFileStorage.saveEntity("chat_messages", "${session}_$id", ChatMessage(id, session, role, text,
            createdAt = order, updatedAt = order, orderKey = order), ChatMessage.serializer())
    }
    private fun bytes(root: Path): Map<String, String> = Files.walk(root).use { paths ->
        paths.filter { Files.isRegularFile(it) }.toList().associate {
            root.relativize(it).toString() to java.security.MessageDigest.getInstance("SHA-256")
                .digest(Files.readAllBytes(it)).joinToString("") { b -> "%02x".format(b) }
        }
    }

    @Test fun `saved current body search is read only literal and independent of title filter`() = runBlocking {
        fixture { app ->
            save(app, "one", "s", "Saved 中文 Literal.[needle] text", MessageRole.USER)
            save(app, "two", "s_child", "Child 中文 literal.[NEEDLE] body")
            save(app, "hidden", "s", "hidden literal.[needle]", MessageRole.SYSTEM)
            val alternative = ChatMessage("alt", "s", MessageRole.ASSISTANT, "stale needle body",
                alternatives = listOf("current selected body", "hidden needle candidate"), currentAlternativeIndex = 0,
                createdAt = 4, updatedAt = 4)
            app.jsonFileStorage.saveEntity("chat_messages", "s_alt", alternative, ChatMessage.serializer())
            val indexes = app.appDataRoot.resolve("entities/chat_message_indexes")
            Files.createDirectories(indexes); Files.writeString(indexes.resolve("s.json"), "broken index stays")
            val before = bytes(app.appDataRoot)
            val search = DesktopChatBodySearch(app.chatRepository)
            assertEquals(listOf("one"), search.search("LITERAL.[needle]", "s").hits.map { it.messageId })
            assertEquals(setOf("s", "s_child"), search.search("literal.[needle]", null).hits.map { it.sessionId }.toSet())
            assertEquals(0L, search.search("hidden needle", "s").totalMatches)
            assertEquals(1L, search.search("current selected", "s").totalMatches)
            assertTrue(app.chatRepository.searchSessions("needle").isEmpty())
            assertEquals(3, app.chatRepository.searchSessions("Title").size)
            assertEquals(before, bytes(app.appDataRoot))
        }
    }
    @Test fun `global failures remain incomplete and do not publish partial rows from a broken session`() = runBlocking {
        fixture { app ->
            save(app, "ok", "other", "needle healthy")
            save(app, "first", "s", "needle must not become a complete partial session")
            val bad = app.appDataRoot.resolve("entities/chat_messages/s_bad.json")
            Files.writeString(bad, "invalid selected JSON")
            val before = bytes(app.appDataRoot)
            val result = DesktopChatBodySearch(app.chatRepository).search("needle", null)
            assertEquals(listOf("other"), result.hits.map { it.sessionId })
            assertEquals(1L, result.totalMatches)
            assertTrue("Title s" in result.failedSessionTitles)
            assertEquals(before, bytes(app.appDataRoot))
        }
    }
    @Test fun `complete count survives bounded result display and deleted or edited hits cannot navigate as fresh`() = runBlocking {
        fixture { app ->
            repeat(207) { save(app, "m$it", "s", "needle $it", order = it.toLong() + 1) }
            val search = DesktopChatBodySearch(app.chatRepository)
            val result = search.search("needle", "s")
            assertEquals(207L, result.totalMatches)
            assertEquals(200, result.hits.size)
            assertEquals("m206", result.hits.first().messageId)
            val hit = result.hits.first()
            assertTrue(search.stillMatches(hit, result.query))
            save(app, hit.messageId, "s", "needle edited after search", order = 207)
            assertFalse(search.stillMatches(hit, result.query))
        }
    }

    @Test fun `selected body search rejects a valid foreign session in the selected file`() = runBlocking {
        fixture { app ->
            save(app, "foreign", "other", "only foreign needle")
            val c = app.primaryChatController
            c.refresh(); c.selectSession("s")
            c.editComposer("keep draft"); c.persistComposer(); c.flushComposerForSnapshot()
            val other = assertNotNull(app.chatRepository.getSession("other"))
            app.jsonFileStorage.saveEntity("chat_sessions", "s", other, ChatSession.serializer())
            val files = app.appDataRoot.resolve("entities/chat_sessions")
            assertTrue(Files.readAllBytes(files.resolve("s.json")).contentEquals(Files.readAllBytes(files.resolve("other.json"))))
            val before = bytes(app.appDataRoot)
            val search = c.savedBodySearch
            search.open("s"); search.editQuery("foreign needle"); search.submit()
            withTimeout(5_000) { while (search.state.value.searching) delay(10) }
            val state = search.state.value
            assertNull(state.result, "WRONG_SESSION_HITS=${state.result?.hits?.map { it.sessionId }}")
            assertNotNull(state.error)
            assertEquals("s", c.state.value.selectedSession?.id)
            assertNull(c.state.value.messageRevealRequest)
            assertEquals("keep draft", c.state.value.composerDraft)
            assertEquals("keep draft", app.chatRepository.getSessionDraft("s"))
            assertEquals(before, bytes(app.appDataRoot))
        }
    }

    @Test fun `global search never claims completeness when a session metadata file is corrupt`() = runBlocking {
        fixture { app ->
            save(app, "ok", "other", "needle healthy")
            Files.writeString(app.appDataRoot.resolve("entities/chat_sessions/bad.json"), "bad session JSON")
            val before = bytes(app.appDataRoot)
            val cold = ChatRepository(JsonFileStorage(app.appDataRoot))
            assertTrue(runCatching { DesktopChatBodySearch(cold).search("needle", null) }.isFailure,
                "GLOBAL_SESSION_METADATA_MUST_NOT_BE_SILENTLY_SKIPPED")
            assertEquals(before, bytes(app.appDataRoot))
        }
    }

    @Test fun `closed search never leaves a deferred settings navigation to an old hit`() = runBlocking {
        fixture { app ->
            save(app, "target", "other", "needle target")
            val c = app.primaryChatController
            c.refresh(); c.selectSession("s")
            c.editSessionSettings { it.copy(supplementarySetting = "unsaved synthetic setting") }
            assertTrue(c.state.value.sessionSettingsDirty)
            val search = c.savedBodySearch
            search.open("s", allSessions = true); search.editQuery("needle"); search.submit()
            withTimeout(5_000) { while (search.state.value.result == null) delay(10) }
            val hit = search.state.value.result!!.hits.single()
            search.navigate(hit, c::openSavedBodySearchResult)
            withTimeout(5_000) { while (search.state.value.navigating) delay(10) }
            search.close()
            c.resolveSessionSettingsLeave(save = false)
            assertEquals("s", c.state.value.selectedSession?.id, "CLOSED_SEARCH_MUST_NOT_REPLAY_DEFERRED_SELECTION")
            assertNull(c.state.value.messageRevealRequest)
        }
    }

    @Test fun `body change during cross session selection refuses final search publication`() = runBlocking {
        fixture { app ->
            save(app, "target", "other", "needle target")
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            val hold = java.util.concurrent.atomic.AtomicBoolean(false)
            val c = DesktopPrimaryChatController(app.characterRepository, app.chatRepository, app.settingsRepository,
                app.effectiveModelResolver, app.formatCardRepository, app.worldBookRepository,
                app.characterSessionService, app.characterResourceStore, taskRuntime = app.taskRuntime,
                afterWindowRead = { if (hold.compareAndSet(true, false)) { entered.complete(Unit); release.await() } })
            try {
                c.refresh(); c.selectSession("s")
                val search = c.savedBodySearch
                search.open("s", allSessions = true); search.editQuery("needle"); search.submit()
                withTimeout(5_000) { while (search.state.value.result == null) delay(10) }
                val hit = search.state.value.result!!.hits.single()
                hold.set(true)
                search.navigate(hit, c::openSavedBodySearchResult)
                withTimeout(5_000) { entered.await() }
                val before = assertNotNull(app.chatRepository.getMessage("target", "other"))
                app.chatRepository.updateMessage(before.copy(content = "new unrelated body"))
                release.complete(Unit)
                withTimeout(5_000) { while (search.state.value.navigating) delay(10) }
                assertEquals("s", c.state.value.selectedSession?.id, "STALE_BODY_MUST_NOT_PUBLISH_SELECTION")
                assertTrue(search.state.value.open)
            } finally { release.complete(Unit); c.closeDraftPersistence() }
        }
    }

    @Test fun `cross session search protects a clean memory editor until editing ends`() = runBlocking {
        fixture { app ->
            save(app, "target", "other", "needle target")
            val c = app.primaryChatController
            c.refresh(); c.selectSession("s")
            val memory = assertNotNull(c.memory)
            memory.open("s")
            withTimeout(5_000) { while (memory.state.value.memory == null || memory.state.value.busy) delay(10) }
            memory.beginHeadEdit()
            assertNotNull(memory.state.value.headDraft)
            assertFalse(memory.state.value.dirty)
            val search = c.savedBodySearch
            search.open("s", allSessions = true); search.editQuery("needle"); search.submit()
            withTimeout(5_000) { while (search.state.value.result == null) delay(10) }
            val hit = search.state.value.result!!.hits.single()
            search.navigate(hit, c::openSavedBodySearchResult)
            withTimeout(5_000) { while (search.state.value.navigating) delay(10) }
            assertEquals("s", c.state.value.selectedSession?.id)
            assertNotNull(memory.state.value.headDraft)
            memory.cancelEditing(); memory.closePanel()
            search.navigate(hit, c::openSavedBodySearchResult)
            withTimeout(5_000) { while (search.state.value.navigating) delay(10) }
            assertEquals("other", c.state.value.selectedSession?.id)
            assertNull(memory.state.value.headDraft)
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
    private suspend fun frame(scene: ImageComposeScene) { scene.render(System.nanoTime()).close(); delay(20) }
    private suspend fun until(scene: ImageComposeScene, condition: () -> Boolean) = withTimeout(12_000) {
        while (!condition()) frame(scene)
        repeat(12) { frame(scene) }
    }
    private fun click(scene: ImageComposeScene, label: String) {
        assertTrue(nodes(scene).first { it.label(label) && it.config.contains(SemanticsActions.OnClick) }
            .config[SemanticsActions.OnClick].action!!.invoke())
    }
    private fun visible(scene: ImageComposeScene, text: String): Boolean {
        val viewport = nodes(scene).single { it.config.getOrNull(SemanticsProperties.TestTag) == "chat-timeline-content" }.boundsInRoot
        return nodes(scene).any { it.label(text) && it.boundsInRoot.height > 0 && it.boundsInRoot.top < viewport.bottom && it.boundsInRoot.bottom > viewport.top }
    }
    private suspend fun actualSearchEntry(crossSession: Boolean) = fixture { app ->
        val count = (ChatRepository.MAX_WINDOW_TURNS + 30) * 2
        val sourceSession = if (crossSession) "other" else "s"
        repeat(count) { i -> save(app, "m$i", sourceSession,
            if (i == 1) "Unique old needle body" else "Synthetic later body $i", order = i.toLong() + 1) }
        val controller = app.primaryChatController
        controller.refresh(); controller.selectSession("s")
        controller.editComposer("Unsent search draft"); controller.persistComposer(); controller.flushComposerForSnapshot()
        val scene = ImageComposeScene(1380, 900, coroutineContext = edt) {
            DesktopPrimaryChatPanel(controller, DesktopShellSize.WIDE, remember { DesktopComposerLayoutState() })
        }
        try {
            repeat(24) { frame(scene) }
            assertFalse(visible(scene, "Unique old needle body"))
            if (!crossSession) assertTrue(controller.state.value.messages.none { it.id == "m1" })
            click(scene, if (crossSession) "跨会话搜索正文" else "搜索当前对话")
            until(scene) { controller.savedBodySearch.state.value.open && nodes(scene).any {
                it.config.getOrNull(SemanticsProperties.TestTag) == "desktop-saved-body-search" } }
            val searchRoot = nodes(scene).single { it.config.getOrNull(SemanticsProperties.TestTag) == "desktop-saved-body-search" }
            fun descendants(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap(::descendants)
            assertTrue(descendants(searchRoot).single { it.config.contains(SemanticsActions.SetText) }
                .config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("Unique old needle")))
            repeat(6) { frame(scene) }
            click(scene, "搜索正文")
            until(scene) { controller.savedBodySearch.state.value.result != null }
            assertEquals(1L, controller.savedBodySearch.state.value.result!!.totalMatches)
            click(scene, "定位到消息")
            until(scene) { !controller.savedBodySearch.state.value.open && visible(scene, "Unique old needle body") }
            assertEquals(sourceSession, controller.state.value.selectedSession?.id)
            assertEquals("m1", controller.state.value.messageRevealRequest?.position?.anchorMessageId)
            assertFalse(controller.state.value.messageRevealRequest!!.pending)
            assertEquals("Unsent search draft", app.chatRepository.getSessionDraft("s"))
            if (!crossSession) assertEquals("Unsent search draft", controller.state.value.composerDraft)
        } finally { scene.close() }
    }
    @Test fun `current chat search button finds unloaded saved body and scrolls actual primary viewport`() = runBlocking(edt) {
        actualSearchEntry(crossSession = false)
    }
    @Test fun `session list body search button crosses sessions and locates actual old message preserving draft`() = runBlocking(edt) {
        actualSearchEntry(crossSession = true)
    }
}
