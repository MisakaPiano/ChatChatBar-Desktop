package com.example.chatbar.data.repository

import android.content.ContextWrapper
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.*
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RepositoryDelayedInitializationSnapshotTest {
    @get:Rule val temp = TemporaryFolder()
    @Test fun firstGetAllAfterSuccessfulBookSaveCannotEraseThePublishedSnapshot(): Unit = runBlocking {
        val root=temp.newFolder();val context=object:ContextWrapper(null){override fun getFilesDir()=root}
        val storage=JsonFileStorage(context);val repo=WorldBookRepository(storage)
        repo.save(WorldBook(id="a",name="Saved",createdAt=1,updatedAt=1))
        val file=File(root,"entities/world_books/a.json");val saved=file.readBytes()
        assertEquals(listOf("Saved"),repo.worldBooks.first().map{it.name})
        file.writeText("{ synthetic failed read after successful save }")
        val failure=runCatching{repo.getAll()}.exceptionOrNull()
        try {
            assertEquals("Later initialization must retain already saved data",listOf("Saved"),repo.worldBooks.first().map{it.name})
            assertTrue("Report incomplete read instead of empty success",failure is IOException)
        } finally { file.writeBytes(saved) }
        assertEquals(listOf("Saved"),repo.getAll().map{it.name})
        assertArrayEquals(saved,file.readBytes())
    }
    @Test fun firstGetAllAfterSuccessfulCardSaveCannotEraseThePublishedSnapshot(): Unit = runBlocking {
        val root=temp.newFolder();val context=object:ContextWrapper(null){override fun getFilesDir()=root}
        val storage=JsonFileStorage(context);val repo=CharacterRepository(storage)
        repo.save(CharacterCard(id="a",name="Saved",greeting="Synthetic",createdAt=1,updatedAt=1))
        val file=File(root,"entities/character_cards/a.json");val saved=file.readBytes()
        assertEquals(listOf("Saved"),repo.characters.first().map{it.name})
        file.writeText("{ synthetic failed read after successful save }")
        val failure=runCatching{repo.getAll()}.exceptionOrNull()
        try {
            assertEquals(listOf("Saved"),repo.characters.first().map{it.name})
            assertTrue(failure is IOException)
        } finally { file.writeBytes(saved) }
        assertEquals(listOf("Saved"),repo.getAll().map{it.name})
        assertArrayEquals(saved,file.readBytes())
    }
}
