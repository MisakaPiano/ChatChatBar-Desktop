package com.example.chatbar.domain.draft

import com.example.chatbar.data.local.EntityEditSource
import org.junit.Assert.*
import org.junit.Test

class WorldBookEditorOriginsTest {
    private val source=EntityEditSource("world_books","w","synthetic-source-hash")
    @Test fun deletionAndInsertionWhileADraftIsWritingRebaseByActualRowTokens() {
        val origins=WorldBookEditorOrigins();origins.reset(source,2)
        val captured=origins.snapshot(2)
        origins.removed(0);origins.appended()
        assertTrue(origins.adoptPublished(source.copy(entityType="edit_drafts",id="draft"),captured))
        assertEquals(listOf(1,null),origins.snapshot(2).origins!!.arrays.getValue("/entries"))
        val second=origins.snapshot(2);origins.removed(0)
        assertTrue(origins.adoptPublished(source.copy(id="new-draft"),second))
        assertEquals(listOf(1),origins.snapshot(1).origins!!.arrays.getValue("/entries"))
    }
    @Test fun anOldCompletionCannotAttachItsSourceAfterTheEditorWasReset() {
        val origins=WorldBookEditorOrigins();origins.reset(source,2);val old=origins.snapshot(2)
        val current=source.copy(id="another");origins.reset(current,2)
        assertFalse(origins.adoptPublished(source,old))
        assertEquals(current,origins.snapshot(2).source)
        assertEquals(listOf(0,1),origins.snapshot(2).origins!!.arrays.getValue("/entries"))
    }
    @Test fun explicitAppendDoesNotBorrowAnExistingOriginAndCountMismatchIsRefused() {
        val origins=WorldBookEditorOrigins();origins.reset(source,1);origins.appended()
        assertEquals(listOf(0,null),origins.snapshot(2).origins!!.arrays.getValue("/entries"))
        assertTrue(runCatching{origins.snapshot(3)}.exceptionOrNull() is IllegalStateException)
    }
}
