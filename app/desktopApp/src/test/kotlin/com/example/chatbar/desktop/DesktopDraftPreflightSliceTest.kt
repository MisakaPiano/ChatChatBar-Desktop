package com.example.chatbar.desktop

import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.*
import com.example.chatbar.data.operation.AppDataOperationGate
import com.example.chatbar.data.repository.*
import java.nio.file.Files
import java.nio.file.Path
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class DesktopDraftPreflightSliceTest {
    private class Gate : AppDataOperationGate {
        val armed = AtomicBoolean(false)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var fail = false
        override suspend fun <T> withNormalOperation(operation: suspend () -> T): T {
            if (armed.compareAndSet(true, false)) {
                entered.complete(Unit)
                release.await()
                if (fail) throw IOException("Synthetic preflight read failure")
            }
            return operation()
        }
    }
    private class Fixture {
        val root = Files.createTempDirectory(Files.createDirectories(Path.of(System.getProperty("ccb.slice.output", System.getProperty("java.io.tmpdir") + "/ccb-draft-preflight-tests"))), "synthetic-")
        val storage = JsonFileStorage(root)
        val gate = Gate()
        val cards = CharacterRepository(JsonFileStorage(root, gate))
        val drafts = EditorDraftRepository(storage)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val original = CharacterCard("card-a", "Synthetic A", greeting = "Synthetic greeting", extensions = "{\"retained\":true}", createdAt = 1, updatedAt = 1)
        val other = original.copy(id = "card-b", name = "Synthetic B")
        val editor = DesktopCharacterEditorController(cards, drafts, WorldBookRepository(storage), FormatCardRepository(storage),
            ChatRepository(storage), DesktopCharacterDraftResources(root, DesktopCharacterResourceStore(root)), storage.json, scope = scope)
        suspend fun seed() {
            CharacterRepository(storage).save(original); CharacterRepository(storage).save(other)
            cards.initialize(); editor.openExisting(original.id)
            editor.edit { it.copy(creatorNotes = "Submitted A") }; editor.flushDraft()
            assertTrue(editor.state.value.draftPersisted)
        }
        suspend fun coldDraft(target: String) = EditorDraftRepository(JsonFileStorage(root)).getForTarget(EditorDraftType.CHARACTER_CARD, target)
        suspend fun finish() { gate.release.complete(Unit); editor.closeAndDrain(); scope.cancel() }
    }
    @Test fun acceptedEditSurvivesSuspendedSaveAndRetry() = runBlocking<Unit> {
        val f = Fixture()
        try {
            f.seed(); f.gate.armed.set(true)
            val saving = async { f.editor.save() }
            withTimeout(5000) { f.gate.entered.await() }
            assertFalse(f.editor.state.value.busy)
            f.editor.edit { it.copy(creatorNotes = "Newer accepted edit") }; f.editor.flushDraft()
            assertEquals("Newer accepted edit", f.coldDraft(f.original.id)?.characterPayload?.creatorNotes)
            f.gate.release.complete(Unit)
            val saved = withTimeout(5000) { saving.await() }
            assertEquals("Newer accepted edit", f.editor.state.value.card?.creatorNotes)
            assertFalse(saved); assertTrue(f.editor.state.value.dirty)
            assertEquals("Newer accepted edit", f.coldDraft(f.original.id)?.characterPayload?.creatorNotes)
            assertEquals("", CharacterRepository(JsonFileStorage(f.root)).getById(f.original.id)?.creatorNotes)
            assertTrue(f.editor.save())
            assertEquals("Newer accepted edit", CharacterRepository(JsonFileStorage(f.root)).getById(f.original.id)?.creatorNotes)
            assertEquals(f.original.extensions, CharacterRepository(JsonFileStorage(f.root)).getById(f.original.id)?.extensions)
            assertNull(f.coldDraft(f.original.id))
        } finally { f.finish() }
    }
    @Test fun lateReadFailureDoesNotMarkNewerForm() = lateFailure(false)
    @Test fun lateReadFailureDoesNotMarkAnotherCard() = lateFailure(true)
    private fun lateFailure(switch: Boolean) = runBlocking<Unit> {
        val f = Fixture()
        try {
            f.seed(); f.gate.fail = true; f.gate.armed.set(true)
            val saving = async { f.editor.save() }
            withTimeout(5000) { f.gate.entered.await() }
            if (switch) { f.editor.discard(); f.editor.openExisting(f.other.id) }
            f.editor.edit { it.copy(creatorNotes = "Newer accepted form") }; f.editor.flushDraft()
            val expected = f.editor.state.value.card
            assertNull(f.editor.state.value.problem)
            f.gate.release.complete(Unit)
            assertFalse(withTimeout(5000) { saving.await() })
            assertEquals(expected, f.editor.state.value.card); assertNull(f.editor.state.value.problem)
            assertEquals("Newer accepted form", f.coldDraft(if(switch) f.other.id else f.original.id)?.characterPayload?.creatorNotes)
            assertEquals(f.original, CharacterRepository(JsonFileStorage(f.root)).getById(f.original.id))
            assertEquals(f.other, CharacterRepository(JsonFileStorage(f.root)).getById(f.other.id))
        } finally { f.finish() }
    }
    @Test fun unchangedFormSavesNormally() = runBlocking<Unit> {
        val f = Fixture()
        try {
            f.seed(); assertTrue(f.editor.save())
            assertEquals("Submitted A", CharacterRepository(JsonFileStorage(f.root)).getById(f.original.id)?.creatorNotes)
            assertNull(f.coldDraft(f.original.id)); assertFalse(f.editor.state.value.dirty)
        } finally { f.finish() }
    }
    @Test fun currentReadFailureStaysVisibleAndRetainsDraft() = runBlocking<Unit> {
        val f = Fixture()
        try {
            f.seed(); f.gate.fail = true; f.gate.armed.set(true)
            val saving = async { f.editor.save() }
            withTimeout(5000) { f.gate.entered.await() }; f.gate.release.complete(Unit)
            assertFalse(withTimeout(5000) { saving.await() })
            assertEquals(CharacterEditorProblem.SAVE_FAILED, f.editor.state.value.problem)
            assertEquals("Submitted A", f.coldDraft(f.original.id)?.characterPayload?.creatorNotes)
            assertEquals(f.original, CharacterRepository(JsonFileStorage(f.root)).getById(f.original.id))
        } finally { f.finish() }
    }
}
