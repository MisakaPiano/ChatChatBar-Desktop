package com.example.chatbar.data.repository

import android.content.ContextWrapper
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.EditorDraft
import com.example.chatbar.data.local.entity.FormatCard
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Complete modeled sibling DTO equality through each shared mutation, not just IDs. */
class R07DraftLastGoodFieldsTest {
    @get:Rule val temp=TemporaryFolder()

    @Test fun completeSiblingDraftSurvivesEveryCommittedMutationAndHealthyReload():Unit=runBlocking {
        val root=temp.newFolder()
        val context=object:ContextWrapper(null){override fun getFilesDir()=root}
        val repo=EditorDraftRepository(JsonFileStorage(context))
        fun draft(id:String)=repo.formatDraft(id,"synthetic-session-$id",
            FormatCard(id=id,name="Name $id",content="Exact body $id\nsecond line",createdAt=123),null)
        val a=repo.save(draft("a"))
        val b=repo.save(draft("b").copy(openModalState="opaque-future-modal",
            draftAssetPaths=listOf("synthetic/b.png"),pendingDeletedAssets=listOf("synthetic/retained.png"),
            pendingDeletedDocumentIds=listOf("synthetic-document")))
        assertEquals(b,repo.getAll().single { it.id==b.id })
        val bf=File(root,"entities/edit_drafts/${b.id}.json")
        val readable=bf.readBytes();bf.writeText("{synthetic-unreadable-sibling");val broken=bf.readBytes()
        suspend fun unchangedSibling() {
            assertEquals("All modeled fields, nested body, modal and pending lists must remain",b,
                repo.getAll().single { it.id==b.id })
            assertArrayEquals(broken,bf.readBytes())
        }
        var first:EditorDraft?=null
        val error=runCatching { first=repo.saveIfUnchanged(a.copy(openModalState="new-owner"),a) }.exceptionOrNull()
        assertEquals("new-owner",repo.getById(a.id)!!.openModalState)
        assertArrayEquals(broken,bf.readBytes())
        assertNull("A committed save must return before any unrelated refresh failure",error)
        unchangedSibling()
        assertNull(repo.saveIfUnchanged(a.copy(openModalState="stale"),a))
        unchangedSibling()
        assertTrue(repo.deleteIfUnchanged(checkNotNull(first)))
        assertFalse(File(root,"entities/edit_drafts/${a.id}.json").exists())
        unchangedSibling()
        val next=repo.save(draft("a").copy(openModalState="next-version"))
        assertEquals(next,repo.getById(next.id));unchangedSibling()
        repo.delete(next.id,requireSuccess=true)
        unchangedSibling()
        bf.writeBytes(readable)
        repo.save(draft("healthy"))
        assertEquals(b,repo.getAll().single { it.id==b.id })
        assertArrayEquals(readable,bf.readBytes())
        assertEquals(b,EditorDraftRepository(JsonFileStorage(context)).getAll().single { it.id==b.id })
    }
}
