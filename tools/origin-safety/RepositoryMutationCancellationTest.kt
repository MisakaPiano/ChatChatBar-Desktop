package com.example.chatbar.data.repository

import android.content.ContextWrapper
import com.example.chatbar.data.local.EntityItemOrigins
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.*
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RepositoryMutationCancellationTest {
    @get:Rule val temp = TemporaryFolder()
    private inner class Fixture {
        val root = temp.newFolder()
        val context = object : ContextWrapper(null) { override fun getFilesDir() = root }
        val storage = JsonFileStorage(context)
        val books = WorldBookRepository(storage)
        val cards = CharacterRepository(storage)
        fun file(type: String, id: String) = File(root, "entities/$type/$id.json")
        init {
            for ((id, name) in listOf("w" to "Before", "o" to "Other")) file("world_books", id).apply {
                parentFile!!.mkdirs(); writeText("""{"id":"$id","name":"$name","createdAt":1,"updatedAt":1,"entries":[]}""")
            }
            for ((id, name) in listOf("c" to "Before", "d" to "Other")) file("character_cards", id).apply {
                parentFile!!.mkdirs(); writeText("""{"id":"$id","name":"$name","greeting":"Synthetic greeting","createdAt":1,"updatedAt":1,"characters":[]}""")
            }
        }
        suspend fun warm() { books.getAll(); cards.getAll() }
        fun name(type: String, id: String) = storage.json.parseToJsonElement(file(type, id).readText()).jsonObject.getValue("name").jsonPrimitive.content
        suspend fun assertBookAfter() {
            assertEquals("After", name("world_books", "w"))
            assertEquals("After", WorldBookRepository(JsonFileStorage(context)).getAll().first { it.id == "w" }.name)
            assertEquals("Warm book cache must include the published value", "After", books.getAll().first { it.id == "w" }.name)
            assertEquals(setOf("w", "o"), books.getAll().map { it.id }.toSet())
        }
        suspend fun assertCardAfter() {
            assertEquals("After", name("character_cards", "c"))
            assertEquals("After", CharacterRepository(JsonFileStorage(context)).getAll().first { it.id == "c" }.name)
            assertEquals("Warm card cache must include the published value", "After", cards.getAll().first { it.id == "c" }.name)
            assertEquals(setOf("c", "d"), cards.getAll().map { it.id }.toSet())
        }
    }

    private suspend fun <T : Any> atPublication(
        f: Fixture, type: String, serializer: KSerializer<T>, observedState: (List<T>) -> Boolean,
        diskState: () -> Boolean, operation: suspend () -> Unit
    ) = coroutineScope {
        val observed = AtomicBoolean(false); var diskAtBoundary = false
        val publishing = launch(start = CoroutineStart.LAZY) { operation() }
        val observer = launch(Dispatchers.Unconfined) {
            f.storage.observeAll(type, serializer).collect { current ->
                if (observedState(current) && observed.compareAndSet(false, true)) {
                    diskAtBoundary = diskState()
                    publishing.cancel(CancellationException("synthetic cancellation at actual publication"))
                }
            }
        }
        try { publishing.start(); withTimeout(15_000) { publishing.join() } }
        finally { observer.cancelAndJoin() }
        assertTrue("Must reach the actual publication notification", observed.get())
        assertTrue("The data must already be published at that signal", diskAtBoundary)
        assertTrue("Must cancel the actual publishing coroutine", publishing.isCancelled)
        assertTrue("Cancellation must not undo committed data", diskState())
    }

    @Test fun originBookSavePublishesTheActualValueBeforeCancellation(): Unit = runBlocking {
        val f = Fixture(); f.warm(); val source = f.books.getForEdit("w")!!
        atPublication(f, "world_books", WorldBook.serializer(), { all -> all.any { it.id == "w" && it.name == "After" } },
            { f.name("world_books", "w") == "After" }) {
            f.books.saveWithItemOrigins(source.value.copy(name = "After"), EntityItemOrigins(source.source, mapOf("/entries" to emptyList())))
        }
        f.assertBookAfter()
    }

    @Test fun originCardSavePublishesTheActualValueBeforeCancellation(): Unit = runBlocking {
        val f = Fixture(); f.warm(); val source = f.cards.getForEdit("c")!!
        atPublication(f, "character_cards", CharacterCard.serializer(), { all -> all.any { it.id == "c" && it.name == "After" } },
            { f.name("character_cards", "c") == "After" }) {
            f.cards.saveWithItemOrigins(source.value.copy(name = "After", updatedAt = 2), EntityItemOrigins(source.source, mapOf("/characters" to emptyList())))
        }
        f.assertCardAfter()
    }

    @Test fun explicitBookReplacementPublishesItsActualValueBeforeCancellation(): Unit = runBlocking {
        val f = Fixture(); f.warm(); val source = f.books.getById("w")!!
        atPublication(f, "world_books", WorldBook.serializer(), { all -> all.any { it.id == "w" && it.name == "After" } },
            { f.name("world_books", "w") == "After" }) { f.books.replace(source.copy(name = "After")) }
        f.assertBookAfter()
    }

    @Test fun explicitCardReplacementPublishesItsActualValueBeforeCancellation(): Unit = runBlocking {
        val f = Fixture(); f.warm(); val source = f.cards.getById("c")!!
        atPublication(f, "character_cards", CharacterCard.serializer(), { all -> all.any { it.id == "c" && it.name == "After" } },
            { f.name("character_cards", "c") == "After" }) { f.cards.replace(source.copy(name = "After", updatedAt = 2)) }
        f.assertCardAfter()
    }

    @Test fun bookDeletionRemovesTheWarmEntryEvenWhenCancelledAfterDeletion(): Unit = runBlocking {
        val f = Fixture(); f.warm(); val other = f.file("world_books", "o").readBytes()
        atPublication(f, "world_books", WorldBook.serializer(), { all -> all.none { it.id == "w" } },
            { !f.file("world_books", "w").exists() }) { f.books.delete("w") }
        assertEquals(setOf("o"), WorldBookRepository(JsonFileStorage(f.context)).getAll().map { it.id }.toSet())
        assertEquals("A deleted book cannot remain in the warm cache", setOf("o"), f.books.getAll().map { it.id }.toSet())
        assertArrayEquals(other, f.file("world_books", "o").readBytes())
    }

    @Test fun cardDeletionRemovesTheWarmEntryEvenWhenCancelledAfterDeletion(): Unit = runBlocking {
        val f = Fixture(); f.warm(); val other = f.file("character_cards", "d").readBytes()
        atPublication(f, "character_cards", CharacterCard.serializer(), { all -> all.none { it.id == "c" } },
            { !f.file("character_cards", "c").exists() }) { f.cards.delete("c") }
        assertEquals(setOf("d"), CharacterRepository(JsonFileStorage(f.context)).getAll().map { it.id }.toSet())
        assertEquals("A deleted card cannot remain in the warm cache", setOf("d"), f.cards.getAll().map { it.id }.toSet())
        assertArrayEquals(other, f.file("character_cards", "d").readBytes())
    }

    @Test fun matchingConditionalDeleteRemovesTheWarmEntryAtPublication(): Unit = runBlocking {
        val f = Fixture(); f.warm()
        atPublication(f, "character_cards", CharacterCard.serializer(), { all -> all.none { it.id == "c" } },
            { !f.file("character_cards", "c").exists() }) { f.cards.deleteWhen("c") { it.name == "Before" } }
        assertEquals(setOf("d"), f.cards.getAll().map { it.id }.toSet())
    }

    @Test fun nonMatchingConditionalDeleteKeepsTheOriginalAndItsWarmSnapshot(): Unit = runBlocking {
        val f = Fixture(); f.warm(); val original = f.file("character_cards", "c").readBytes()
        assertFalse(f.cards.deleteWhen("c") { it.name == "another version" })
        assertArrayEquals(original, f.file("character_cards", "c").readBytes())
        assertEquals("Before", f.cards.getAll().first { it.id == "c" }.name)
    }

    @Test fun cancellationWhileQueuedBeforeWritingLeavesFilesAndWarmCacheIntact(): Unit = runBlocking {
        withTimeout(10_000) {
            val f = Fixture(); f.warm(); val source = f.books.getForEdit("w")!!
            val original = f.file("world_books", "w").readBytes()
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            val holder = launch { f.storage.withEntityRepresentations(setOf("world_books")) { entered.complete(Unit); release.await() } }
            entered.await()
            val saving = launch(start = CoroutineStart.UNDISPATCHED) {
                f.books.saveWithItemOrigins(source.value.copy(name = "After"), EntityItemOrigins(source.source, mapOf("/entries" to emptyList())))
            }
            try { saving.cancelAndJoin() } finally { release.complete(Unit) }
            holder.join()
            assertTrue(saving.isCancelled)
            assertArrayEquals(original, f.file("world_books", "w").readBytes())
            assertEquals("Before", f.books.getAll().first { it.id == "w" }.name)
        }
    }

    @Test fun rejectedUnreadableSourceDoesNotDiscardTheLastGoodWarmSnapshot(): Unit = runBlocking {
        val f = Fixture(); f.warm(); val source = f.books.getForEdit("w")!!
        val broken = "{ synthetic unreadable original }".toByteArray()
        f.file("world_books", "w").writeBytes(broken)
        assertTrue(runCatching { f.books.saveWithItemOrigins(source.value.copy(name = "After"),
            EntityItemOrigins(source.source, mapOf("/entries" to emptyList()))) }.exceptionOrNull() is IOException)
        assertArrayEquals(broken, f.file("world_books", "w").readBytes())
        assertEquals(setOf("w", "o"), f.books.getAll().map { it.id }.toSet())
        assertEquals("Before", f.books.getAll().first { it.id == "w" }.name)
    }

    @Test fun anAlreadyProtectedCopyStaysVisibleAfterActualPublicationCancellation(): Unit = runBlocking {
        val f = Fixture(); f.warm()
        atPublication(f, "world_books", WorldBook.serializer(), { all -> all.any { it.id == "copy" } },
            { f.file("world_books", "copy").exists() }) {
            f.books.copyRepresentationFrom("w") { it.copy(id = "copy", name = "Copy", updatedAt = 2) }
        }
        assertEquals(setOf("w", "o", "copy"), f.books.getAll().map { it.id }.toSet())
    }

    @Test fun copyFailureBeforePublicationKeepsTheLastGoodWarmSource(): Unit = runBlocking {
        val f = Fixture(); f.warm(); val broken = "{ unreadable source must remain }".toByteArray()
        f.file("world_books", "w").writeBytes(broken)
        assertTrue(runCatching { f.books.copyRepresentationFrom("w") { it.copy(id = "copy", name = "Copy") } }.isFailure)
        assertArrayEquals(broken, f.file("world_books", "w").readBytes())
        assertFalse(f.file("world_books", "copy").exists())
        assertEquals("Failure must not discard the known warm source", setOf("w", "o"), f.books.getAll().map { it.id }.toSet())
    }
}
