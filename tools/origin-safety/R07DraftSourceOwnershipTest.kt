package com.example.chatbar.domain.draft

import com.example.chatbar.data.local.EntityEditRecord
import com.example.chatbar.data.local.EntityEditSource
import com.example.chatbar.data.local.entity.EditorDraft
import com.example.chatbar.data.local.entity.EditorDraftMode
import com.example.chatbar.data.local.entity.EditorDraftType
import org.junit.Test
import org.junit.Assert.*

class R07DraftSourceOwnershipTest {
    @Test fun equalDtoVersionsDoNotTransferAnotherSnapshotsRawAuthority() {
        val old = EditorDraft(id = "character_card_c", entityType = EditorDraftType.CHARACTER_CARD,
            mode = EditorDraftMode.EDIT, targetId = "c", draftSessionId = "synthetic", createdAt = 1, updatedAt = 1)
        val newer = old.copy()
        assertEquals(old, newer); assertNotSame(old, newer)
        val oldSource = EntityEditSource("edit_drafts", old.id, "a".repeat(64))
        val newSource = oldSource.copy(rawSha256 = "b".repeat(64))
        val snapshots = EditorDraftSnapshots()
        snapshots.rememberSource(EntityEditRecord(old, oldSource))
        snapshots.rememberSource(EntityEditRecord(newer, newSource))
        assertEquals("A raw receipt remains owned by the exact snapshot which obtained it", oldSource, snapshots.sourceOf(old))
        assertEquals(newSource, snapshots.sourceOf(newer))
        assertNull("DTO equality must not manufacture a raw-version receipt", snapshots.sourceOf(old.copy()))
    }
}
