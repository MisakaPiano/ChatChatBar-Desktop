package com.example.chatbar.data.repository

import android.content.ContextWrapper
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.*
import com.sun.nio.file.ExtendedOpenOption
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RepositoryWindowsUnreadableProjectionTest {
    @get:Rule val temp = TemporaryFolder()
    @Test fun deniedOtherBookReadKeepsOriginalBytesAndTheCommittedWarmProjection(): Unit = runBlocking {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val root=temp.newFolder();val context=object:ContextWrapper(null){override fun getFilesDir()=root}
        val storage=JsonFileStorage(context);val repo=WorldBookRepository(storage)
        val original=WorldBook(id="a",name="Before",createdAt=1,updatedAt=1)
        storage.saveEntity("world_books","a",original,WorldBook.serializer())
        storage.saveEntity("world_books","b",original.copy(id="b",name="Other"),WorldBook.serializer())
        repo.getAll()
        val file=File(root,"entities/world_books/b.json");val bytes=file.readBytes()
        FileChannel.open(file.toPath(),StandardOpenOption.READ,ExtendedOpenOption.NOSHARE_READ).use {
            assertTrue("Real new read must fail while original bytes are still held",runCatching{file.readBytes()}.exceptionOrNull() is IOException)
            val failure=runCatching{repo.save(original.copy(name="After"))}.exceptionOrNull()
            assertEquals("After",WorldBookRepository(JsonFileStorage(context)).getById("a",requireReadable=true)!!.name)
            assertEquals(setOf("a","b"),repo.getAll().map{it.id}.toSet())
            assertEquals("After",repo.getAll().first{it.id=="a"}.name)
            assertTrue("Complete-read error remains visible",failure is IOException)
        }
        assertArrayEquals("Denied read must not rewrite or delete B",bytes,file.readBytes())
        repo.save(original.copy(name="Final"))
        assertEquals(setOf("Final","Other"),repo.getAll().map{it.name}.toSet())
        assertArrayEquals(bytes,file.readBytes())
    }
    @Test fun deniedOtherCardReadKeepsOriginalBytesAndTheCommittedWarmProjection(): Unit = runBlocking {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val root=temp.newFolder();val context=object:ContextWrapper(null){override fun getFilesDir()=root}
        val storage=JsonFileStorage(context);val repo=CharacterRepository(storage)
        val original=CharacterCard(id="a",name="Before",greeting="Synthetic",createdAt=1,updatedAt=1)
        storage.saveEntity("character_cards","a",original,CharacterCard.serializer())
        storage.saveEntity("character_cards","b",original.copy(id="b",name="Other"),CharacterCard.serializer())
        repo.getAll()
        val file=File(root,"entities/character_cards/b.json");val bytes=file.readBytes()
        FileChannel.open(file.toPath(),StandardOpenOption.READ,ExtendedOpenOption.NOSHARE_READ).use {
            assertTrue(runCatching{file.readBytes()}.exceptionOrNull() is IOException)
            val failure=runCatching{repo.replace(original.copy(name="After"))}.exceptionOrNull()
            assertEquals("After",CharacterRepository(JsonFileStorage(context)).getById("a",requireReadable=true)!!.name)
            assertEquals(setOf("a","b"),repo.getAll().map{it.id}.toSet())
            assertEquals("After",repo.getAll().first{it.id=="a"}.name)
            assertTrue(failure is IOException)
        }
        assertArrayEquals(bytes,file.readBytes())
        repo.replace(original.copy(name="Final"))
        assertEquals(setOf("Final","Other"),repo.getAll().map{it.name}.toSet())
        assertArrayEquals(bytes,file.readBytes())
    }
}
