package com.example.chatbar.desktop

import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.*
import com.example.chatbar.data.operation.AppDataOperationGate
import com.example.chatbar.data.repository.*
import com.example.chatbar.domain.card.NamePolicy
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class DesktopSaveAsNewSnapshotTest {
    private class Pause : AppDataOperationGate {
        val armed = AtomicBoolean()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var fail = false
        override suspend fun <T> withNormalOperation(operation: suspend () -> T): T {
            if (armed.compareAndSet(true, false)) {
                entered.complete(Unit)
                release.await()
                if (fail) throw IOException("Synthetic copy read failure")
            }
            return operation()
        }
    }

    private class Fixture {
        val root = Files.createTempDirectory(Files.createDirectories(Path.of(System.getProperty(
            "ccb.slice.output", System.getProperty("java.io.tmpdir") + "/ccb-copy-snapshot-tests"))), "copy-")
        val storage = JsonFileStorage(root)
        val draftPause = Pause()
        val namePause = Pause()
        val cards = CharacterRepository(JsonFileStorage(root, namePause))
        val drafts = EditorDraftRepository(JsonFileStorage(root, draftPause))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val original = CharacterCard("card-a", "Synthetic A", greeting = "Synthetic greeting", createdAt = 1, updatedAt = 1)
        val other = original.copy(id = "card-b", name = "Synthetic B")
        val editor = DesktopCharacterEditorController(cards, drafts, WorldBookRepository(storage), FormatCardRepository(storage),
            ChatRepository(storage), DesktopCharacterDraftResources(root, DesktopCharacterResourceStore(root)), storage.json, scope = scope)
        val originalFile get() = root.resolve("entities/character_cards/card-a.json")
        suspend fun seedConflict() {
            cards.save(original); cards.save(other); cards.initialize()
            editor.openExisting(original.id)
            editor.edit { it.copy(name = "Submitted") }; editor.flushDraft()
            cards.save(original.copy(greeting = "External change", updatedAt = 500))
            assertFalse(editor.save())
            assertEquals(CharacterEditorProblem.SOURCE_CHANGED, editor.state.value.problem)
        }
        suspend fun coldDraft(id: String?) = EditorDraftRepository(JsonFileStorage(root)).getForTarget(EditorDraftType.CHARACTER_CARD, id)
        suspend fun seedRecoveredConflict() {
            val writer = CharacterRepository(storage)
            writer.save(original); writer.save(other)
            drafts.save(drafts.characterDraft(original.id, "recovered-conflict", original.copy(name = "Submitted"),
                original, emptyList(), emptyList(), emptyList()))
            writer.save(original.copy(greeting = "External change", updatedAt = 500))
            // A recovered conflict can be opened before this repository's first list read.
            editor.openExisting(original.id)
            assertEquals(CharacterEditorProblem.SOURCE_CHANGED, editor.state.value.problem)
        }
        suspend fun independentDraft(): EditorDraft {
            val draft = drafts.characterDraft(null, "independent-session", other.copy(id = "independent", name = "Independent"),
                null, emptyList(), emptyList(), emptyList())
            return drafts.save(draft)
        }
        suspend fun finish() {
            draftPause.release.complete(Unit); namePause.release.complete(Unit)
            editor.closeAndDrain(); scope.cancel()
        }
    }

    @Test fun acceptedEditRequiresExplicitCopyRetryBeforeOriginalAndCopyDraftCleanup() = runBlocking<Unit> {
        val f = Fixture()
        try {
            f.seedConflict()
            val originalBytes = Files.readAllBytes(f.originalFile)
            val session = f.editor.state.value.draftSessionId
            f.draftPause.armed.set(true)
            val copying = async { f.editor.saveAsNew() }
            withTimeout(5000) { f.draftPause.entered.await() }
            f.editor.edit { it.copy(name = "New input") }; f.editor.flushDraft()
            assertEquals("New input", f.coldDraft(f.original.id)?.characterPayload?.name)
            f.draftPause.release.complete(Unit); withTimeout(5000) { copying.await() }
            assertEquals(f.original.id, f.editor.state.value.targetId)
            assertEquals(session, f.editor.state.value.draftSessionId)
            assertEquals("New input", f.editor.state.value.card?.name)
            assertEquals(CharacterEditorProblem.SOURCE_CHANGED, f.editor.state.value.problem)
            assertNull(f.coldDraft(null)); assertEquals(2, f.cards.getAll().size)
            val expectedName = NamePolicy.nextCopyName("New input", f.cards.getAll().map { it.name })
            f.editor.saveAsNew()
            val newId = f.editor.state.value.card!!.id
            assertNull(f.editor.state.value.targetId)
            assertEquals(expectedName, f.coldDraft(null)?.characterPayload?.name)
            assertEquals("New input", f.coldDraft(f.original.id)?.characterPayload?.name)
            assertTrue(f.editor.save())
            assertEquals(expectedName, CharacterRepository(JsonFileStorage(f.root)).getById(newId)?.name)
            assertTrue(originalBytes.contentEquals(Files.readAllBytes(f.originalFile)))
            assertNull(f.coldDraft(null)); assertNull(f.coldDraft(f.original.id))
        } finally { f.finish() }
    }

    @Test fun lateDraftReadFailureDoesNotMarkNewInput() = lateRead(fail = true, switch = false)
    @Test fun lateDraftReadFailureDoesNotMarkAnotherCard() = lateRead(fail = true, switch = true)
    @Test fun lateOccupiedNewDraftDoesNotOverwriteNewInput() = lateRead(fail = false, switch = false, occupied = true)

    private fun lateRead(fail: Boolean, switch: Boolean, occupied: Boolean = false) = runBlocking<Unit> {
        val f = Fixture()
        try {
            f.seedConflict()
            val independent = if (occupied) f.independentDraft() else null
            f.draftPause.fail = fail; f.draftPause.armed.set(true)
            val copying = async { f.editor.saveAsNew() }
            withTimeout(5000) { f.draftPause.entered.await() }
            if (switch) { f.editor.discard(); f.editor.openExisting(f.other.id) }
            f.editor.edit { it.copy(name = "New input") }; f.editor.flushDraft()
            val before = f.editor.state.value
            f.draftPause.release.complete(Unit); withTimeout(5000) { copying.await() }
            assertEquals(before, f.editor.state.value)
            assertEquals("New input", f.coldDraft(if (switch) f.other.id else f.original.id)?.characterPayload?.name)
            assertEquals(independent, f.coldDraft(null))
        } finally { f.finish() }
    }

    @Test fun independentNewDraftStillBlocksCurrentCopy() = runBlocking<Unit> {
        val f = Fixture()
        try {
            f.seedConflict(); val independent = f.independentDraft()
            f.editor.saveAsNew()
            assertEquals(f.original.id, f.editor.state.value.targetId)
            assertEquals("Submitted", f.editor.state.value.card?.name)
            assertEquals(CharacterEditorProblem.NEW_DRAFT_EXISTS, f.editor.state.value.problem)
            assertEquals(independent, f.coldDraft(null))
            assertEquals("Submitted", f.coldDraft(f.original.id)?.characterPayload?.name)
        } finally { f.finish() }
    }

    @Test fun currentDraftReadFailureIsVisibleAndPreservesConflictDraft() = runBlocking<Unit> {
        val f = Fixture()
        try {
            f.seedConflict(); f.draftPause.fail = true; f.draftPause.armed.set(true)
            val copying = async { f.editor.saveAsNew() }
            withTimeout(5000) { f.draftPause.entered.await() }
            f.draftPause.release.complete(Unit); withTimeout(5000) { copying.await() }
            assertEquals(CharacterEditorProblem.DRAFT_FAILED, f.editor.state.value.problem)
            assertEquals(f.original.id, f.editor.state.value.targetId)
            assertEquals("Submitted", f.coldDraft(f.original.id)?.characterPayload?.name)
            assertNull(f.coldDraft(null))
        } finally { f.finish() }
    }

    @Test fun currentNameReadFailureKeepsConflictAndAllowsRetry() = runBlocking<Unit> {
        val f = Fixture()
        try {
            f.seedRecoveredConflict()
            val original = Files.readAllBytes(f.originalFile)
            f.namePause.fail = true
            f.namePause.armed.set(true)
            f.namePause.release.complete(Unit)
            f.editor.saveAsNew()
            assertTrue(f.namePause.entered.isCompleted)
            assertTrue(f.editor.state.value.saveAsNewFailed)
            assertEquals(CharacterEditorProblem.SOURCE_CHANGED, f.editor.state.value.problem)
            assertNull(f.coldDraft(null))
            assertEquals("Submitted", f.coldDraft(f.original.id)?.characterPayload?.name)
            f.namePause.fail = false
            f.editor.saveAsNew()
            assertFalse(f.editor.state.value.saveAsNewFailed)
            assertNull(f.editor.state.value.targetId)
            assertNotNull(f.coldDraft(null))
            assertArrayEquals(original, Files.readAllBytes(f.originalFile))
        } finally { f.finish() }
    }

    @Test fun lateNameLookupDoesNotOverwriteNewInput() = lateNameLookup(false)
    @Test fun lateNameLookupFailureDoesNotMarkNewInput() = lateNameLookup(true)
    private fun lateNameLookup(fail: Boolean) = runBlocking<Unit> {
        val f = Fixture()
        try {
            f.seedRecoveredConflict(); f.namePause.fail = fail; f.namePause.armed.set(true)
            val copying = async { f.editor.saveAsNew() }
            withTimeout(5000) { f.namePause.entered.await() }
            f.editor.edit { it.copy(name = "New input") }; f.editor.flushDraft()
            val before = f.editor.state.value
            f.namePause.release.complete(Unit); withTimeout(5000) { copying.await() }
            assertEquals(before, f.editor.state.value)
            assertEquals("New input", f.coldDraft(f.original.id)?.characterPayload?.name)
            assertNull(f.coldDraft(null))
        } finally { f.finish() }
    }

    @Test fun readOnlyCommunityCardCanStillBeCopiedAndSaved() = runBlocking<Unit> {
        val f = Fixture()
        try {
            val source = f.original.copy(communityItemId = "synthetic-community", communityItemTitle = "Synthetic title")
            f.cards.save(source); f.cards.initialize(); f.editor.openExisting(source.id)
            val bytes = Files.readAllBytes(f.originalFile)
            f.editor.saveAsNew()
            assertNull(f.editor.state.value.targetId)
            assertNull(f.editor.state.value.card?.communityItemId)
            val newId = f.editor.state.value.card!!.id
            assertTrue(f.editor.save())
            assertNotNull(CharacterRepository(JsonFileStorage(f.root)).getById(newId))
            assertTrue(bytes.contentEquals(Files.readAllBytes(f.originalFile)))
        } finally { f.finish() }
    }
}
