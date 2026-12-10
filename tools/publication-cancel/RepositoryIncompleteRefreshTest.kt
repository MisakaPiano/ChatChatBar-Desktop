package com.example.chatbar.data.repository

import android.content.ContextWrapper
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.*
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RepositoryIncompleteRefreshTest {
    @get:Rule val temp = TemporaryFolder()
    @Test fun postSaveRefreshDoesNotEraseAnUnreadableOtherBook(): Unit = runBlocking {
        val root = temp.newFolder(); val context = object : ContextWrapper(null) { override fun getFilesDir() = root }
        val storage = JsonFileStorage(context); val repo = WorldBookRepository(storage)
        val book = WorldBook(id = "a", name = "Before", createdAt = 1, updatedAt = 1)
        storage.saveEntity("world_books", "a", book, WorldBook.serializer())
        storage.saveEntity("world_books", "b", book.copy(id = "b", name = "Other"), WorldBook.serializer())
        repo.getAll()
        val other = File(root, "entities/world_books/b.json"); val broken = "{ unreadable other book }".toByteArray(); other.writeBytes(broken)
        val outcome = runCatching { repo.save(book.copy(name = "After")) }
        assertEquals("Committed target must remain readable", "After", WorldBookRepository(JsonFileStorage(context)).getById("a", requireReadable = true)!!.name)
        assertArrayEquals(broken, other.readBytes())
        assertEquals("Incomplete refresh must not delete the last-good other record", setOf("a", "b"), repo.getAll().map { it.id }.toSet())
        assertEquals("After", repo.getAll().first { it.id == "a" }.name)
        assertTrue("Report the failed complete read", outcome.exceptionOrNull() is IOException)
        other.writeText(storage.json.encodeToString(WorldBook.serializer(), book.copy(id = "b", name = "Recovered")))
        repo.save(book.copy(name = "Final"))
        assertEquals(setOf("Final", "Recovered"), repo.getAll().map { it.name }.toSet())
    }

    @Test fun postReplacementRefreshDoesNotEraseAnUnreadableOtherCard(): Unit = runBlocking {
        val root = temp.newFolder(); val context = object : ContextWrapper(null) { override fun getFilesDir() = root }
        val storage = JsonFileStorage(context); val repo = CharacterRepository(storage)
        val card = CharacterCard(id = "a", name = "Before", greeting = "Synthetic", createdAt = 1, updatedAt = 1)
        storage.saveEntity("character_cards", "a", card, CharacterCard.serializer())
        storage.saveEntity("character_cards", "b", card.copy(id = "b", name = "Other"), CharacterCard.serializer())
        repo.getAll()
        val other = File(root, "entities/character_cards/b.json"); val broken = "{ unreadable other card }".toByteArray(); other.writeBytes(broken)
        val outcome = runCatching { repo.replace(card.copy(name = "After")) }
        assertEquals("After", CharacterRepository(JsonFileStorage(context)).getById("a", requireReadable = true)!!.name)
        assertArrayEquals(broken, other.readBytes())
        assertEquals("Incomplete refresh must retain the last-good other card", setOf("a", "b"), repo.getAll().map { it.id }.toSet())
        assertEquals("After", repo.getAll().first { it.id == "a" }.name)
        assertTrue(outcome.exceptionOrNull() is IOException)
        other.writeText(storage.json.encodeToString(CharacterCard.serializer(), card.copy(id = "b", name = "Recovered")))
        repo.replace(card.copy(name = "Final"))
        assertEquals(setOf("Final", "Recovered"), repo.getAll().map { it.name }.toSet())
    }
}
