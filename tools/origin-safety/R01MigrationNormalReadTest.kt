package com.example.chatbar.domain.card

import android.content.ContextWrapper
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.CharacterCard
import com.example.chatbar.data.local.entity.CharacterInfo
import com.example.chatbar.data.local.entity.WorldBook
import com.example.chatbar.data.repository.CharacterRepository
import com.example.chatbar.data.repository.WorldBookRepository
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** SOURCE_ONLY: production migration + calibrated host IO; no elapsed-time oracle. */
class R01MigrationNormalReadTest {
    @get:Rule val temp = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }

    @Test fun alreadyNormalizedSpeakerReadGrowth() = runBlocking { observe("clean") }
    @Test fun oneDirtySpeakerReadGrowth() = runBlocking { observe("single") }
    @Test fun alreadyMigratedWorldBookReadGrowth() = runBlocking { observe("world") }

    private suspend fun observe(scenario: String) {
        val samples = mutableListOf<Pair<Int, Int>>()
        for (n in listOf(24, 48, 96)) {
            val root = temp.newFolder()
            val storage = JsonFileStorage(object : ContextWrapper(null) {
                override fun getFilesDir(): File = root
            })
            fun dirty(i: Int) = scenario == "all" || scenario == "single" && i == 17
            val cards = (0 until n).associate { i ->
                "card-$i" to CharacterCard(id = "card-$i", name = "Synthetic-$i",
                    characters = if (dirty(i)) listOf(CharacterInfo("a", " A "), CharacterInfo("b", "A"))
                        else listOf(CharacterInfo("a", "A-$i")), createdAt = 1, updatedAt = 9,
                    boundWorldBookId = if (scenario == "worldDirty") "book" else null)
            }
            storage.saveAll("character_cards", cards, CharacterCard.serializer())
            if (scenario == "worldDirty") storage.saveEntity("world_books", "book",
                WorldBook(id = "book", name = "Synthetic", createdAt = 1, updatedAt = 1), WorldBook.serializer())
            val directory = File(root, "entities/character_cards")
            val original = directory.listFiles()!!.filter { it.extension == "json" }.associateWith { it.readBytes() }
            val repository = CharacterRepository(storage)
            val sample = ReadObserver(directory).use { reads ->
                reads.calibrate(File(directory, "card-0.json"))
                val before = reads.snapshot()
                if (scenario.startsWith("world")) WorldBookMigration(storage, repository, WorldBookRepository(storage)).run()
                else CharacterSpeakerMigration(storage, repository).run()
                val after = reads.snapshot()
                val opens = after.opens - before.opens
                val published = after.published - before.published
                val expectedWrites = when (scenario) { "all", "worldDirty" -> n; "single" -> 1; else -> 0 }
                assertEquals("Observed writes must match actual migration", expectedWrites, published)
                assertTrue("Backend must observe actual catalog reads", opens >= n)
                println("R01_READ_OBSERVATION scenario=$scenario n=$n opens=$opens published=$published")
                opens
            }
            // Verify data only after closing the observer, so these reads do not inflate it.
            for ((file, bytes) in original) {
                val i = file.nameWithoutExtension.removePrefix("card-").toInt()
                if (!dirty(i) && scenario != "worldDirty") assertArrayEquals(bytes, file.readBytes())
                val saved = json.decodeFromString(CharacterCard.serializer(), file.readText())
                assertEquals("card-$i", saved.id)
                if (scenario == "worldDirty") {
                    assertEquals(listOf("book"), saved.worldBookIds)
                    assertNull(saved.boundWorldBookId)
                    assertTrue(saved.updatedAt >= 9L)
                    val previous = cards.getValue("card-$i")
                    assertEquals(previous, saved.copy(worldBookIds = previous.worldBookIds,
                        boundWorldBookId = previous.boundWorldBookId, updatedAt = previous.updatedAt))
                } else assertEquals(9L, saved.updatedAt)
                assertEquals(if (dirty(i)) listOf("A", "A (2)") else listOf("A-$i"), saved.characters.map { it.name })
            }
            val once = original.keys.associateWith { it.readBytes() }
            if (scenario.startsWith("world")) WorldBookMigration(storage, repository, WorldBookRepository(storage)).run()
            else CharacterSpeakerMigration(storage, repository).run()
            once.forEach { (file, bytes) -> assertArrayEquals(bytes, file.readBytes()) }
            assertTrue(sample > 0)
            samples.add(n to sample)
        }
        assertTrue("Normal path exceeds frozen linear bound: scenario=$scenario samples=$samples",
            samples.all { (n, opens) -> opens <= 8*n+16 })
    }

    private data class Sample(val opens: Int, val published: Int)
    private class ReadObserver(directory: File) : AutoCloseable {
        private val sentinel = File(directory, "r01-sentinel.bin").apply { writeBytes(byteArrayOf(7)) }
        private val executor = Executors.newSingleThreadExecutor()
        private val process: Process
        private val input: java.io.BufferedReader
        init {
            val script = File(requireNotNull(System.getProperty("r01.observerScript")) { "Host observer path is required" })
            require(script.isFile) { "Host observer source unavailable" }
            process = try {
                ProcessBuilder("python3", "-u", script.absolutePath, directory.absolutePath, sentinel.name)
                    .redirectErrorStream(true).start()
            } catch (error: Throwable) {
                executor.shutdownNow()
                throw error
            }
            input = process.inputStream.bufferedReader()
            try {
                check(line() == "READY") { "Real host inotify did not establish its watch" }
            } catch (error: Throwable) {
                close()
                throw error
            }
        }
        private fun line(): String = executor.submit<String> { requireNotNull(input.readLine()) { "Observer exited" } }
            .get(15, TimeUnit.SECONDS)
        fun snapshot(): Sample {
            sentinel.inputStream().use { check(it.read() == 7) }
            val row = Json.parseToJsonElement(line()).jsonObject
            return Sample(row.getValue("opens").jsonPrimitive.int, row.getValue("published").jsonPrimitive.int)
        }
        fun calibrate(file: File) {
            val before = snapshot()
            repeat(3) { file.inputStream().use { it.read() } }
            val after = snapshot()
            assertEquals("Counting backend must separate three real file opens", 3, after.opens - before.opens)
            assertEquals(0, after.published - before.published)
        }
        override fun close() {
            process.destroy()
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
            input.close()
            executor.shutdownNow()
        }
    }
}
