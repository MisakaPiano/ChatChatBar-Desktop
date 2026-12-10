package com.example.chatbar.domain.card

import android.content.ContextWrapper
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.CharacterCard
import com.example.chatbar.data.repository.CharacterRepository
import java.io.File
import java.io.StringReader
import java.io.StringWriter
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class SpeakerMigrationRawBoundaryTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private fun raw() = """{ "id":"card", "name":"Synthetic", "createdAt":1, "updatedAt":9,
        "futureRoot": { "name":"Alice", "number":1e+05, "escaped":"\u0041", "path":"file:///unowned.img" },
        "characters":[{"id":"a","name":"Alice","future":{"raw":true}},
        {"id":"b","name":"Alice","future":{"name":"Alice"}}] }"""
    private fun setup(raw: String): Triple<JsonFileStorage, CharacterRepository, File> {
        val dir = temporary.newFolder()
        val file = File(dir, "entities/character_cards/card.json").apply { parentFile!!.mkdirs(); writeText(raw) }
        val storage = JsonFileStorage(object : ContextWrapper(null) { override fun getFilesDir() = dir })
        return Triple(storage, CharacterRepository(storage), file)
    }
    private fun rewrite(raw: String): String {
        val current = json.decodeFromString<CharacterCard>(raw)
        val planned = current.copy(characters = CharacterSpeakerNamePolicy.normalizeUnique(current.characters))
        return StringWriter().also { CharacterSpeakerRawRepresentation.copy(StringReader(raw), it, current, planned) }.toString()
    }
    /** Let the real migration acquire its complete input first, then suspend at
     * the existing storage write lock before changing the actual row. This
     * preserves the stale-plan contract when migration now reloads cold input. */
    private suspend fun atRewriteAdmission(
        storage: JsonFileStorage, repository: CharacterRepository, update: suspend () -> Unit
    ) = coroutineScope {
        @Suppress("UNCHECKED_CAST")
        val mutexes = JsonFileStorage::class.java.getDeclaredField("entityMutexes")
            .apply { isAccessible = true }.get(storage) as ConcurrentHashMap<String, Mutex>
        val real = mutexes.getValue("character_cards")
        val reached = CompletableDeferred<Unit>(); val resume = CompletableDeferred<Unit>()
        mutexes["character_cards"] = object : Mutex by real {
            override suspend fun lock(owner: Any?) {
                if (!reached.isCompleted && Thread.currentThread().stackTrace.any {
                        it.methodName.contains("rewriteEntityIfUnchanged") }) {
                    reached.complete(Unit); resume.await()
                }
                real.lock(owner)
            }
        }
        val migration = async(Dispatchers.Default) { CharacterSpeakerMigration(storage, repository).run() }
        try {
            withTimeout(15_000) { reached.await() }
            update(); resume.complete(Unit)
            withTimeout(15_000) { migration.await() }
        } finally {
            resume.complete(Unit); migration.cancelAndJoin(); mutexes["character_cards"] = real
        }
    }

    @Test fun onlyTheDirectChangedNameTokenChanges() {
        val raw = raw()
        val token = "\"id\":\"b\",\"name\":\"Alice\""
        assertEquals(raw.replace(token, "\"id\":\"b\",\"name\":\"Alice (2)\""), rewrite(raw))
    }
    @Test fun escapedKeysAndBlankUnchangedNamesRemainLiteral() {
        val raw = """{"id":"card","name":"Synthetic","createdAt":1,"updatedAt":9,
            "cha\u0072acters":[{"id":"blank","name":""},{"id":"a","name":"Alice"},{"id":"b","na\u006de":"Alice"}]}"""
        val rewritten = rewrite(raw)
        assertEquals(raw.replace("\"na\\u006de\":\"Alice\"", "\"na\\u006de\":\"Alice (2)\""), rewritten)
    }
    @Test fun largeUnownedSubtreePassesThroughWithoutResourceInterpretation() {
        val payload = "a".repeat(1024 * 1024)
        val raw = raw().replace("1e+05", "1e+05, \"large\":\"$payload\"")
        val target = "\"id\":\"b\",\"name\":\"Alice\""
        assertEquals(raw.replace(target, "\"id\":\"b\",\"name\":\"Alice (2)\""), rewrite(raw))
    }
    @Test fun duplicateNamePropertyRefusesWriteAndLeavesOriginalBytes(): Unit = runBlocking {
        val raw = raw().replace("\"id\":\"b\",\"name\":\"Alice\"", "\"id\":\"b\",\"name\":\"Alice\",\"name\":\"Alice\"")
        val (storage, repository, file) = setup(raw)
        val before = file.readBytes()
        CharacterSpeakerMigration(storage, repository).run()
        assertArrayEquals(before, file.readBytes())
        assertFalse(file.parentFile!!.listFiles()!!.any { it.extension == "tmp" })
    }
    @Test fun changedLatestRowIsNotOverwrittenAndCacheRefreshes(): Unit = runBlocking {
        val (storage, repository, file) = setup(raw())
        repository.initialize()
        var newer: ByteArray? = null
        atRewriteAdmission(storage, repository) {
            // A real normal writer publishes after migration captured its input.
            val current = repository.getById("card")!!
            repository.save(current.copy(name = "Newer formal title", updatedAt = 77))
            newer = file.readBytes()
        }
        assertArrayEquals(newer!!, file.readBytes())
        assertEquals("Newer formal title", repository.getAll().single().name)
        assertEquals(77L, repository.getAll().single().updatedAt)
    }
    @Test fun deletedLatestRowIsNotResurrected(): Unit = runBlocking {
        val (storage, repository, file) = setup(raw())
        repository.initialize()
        atRewriteAdmission(storage, repository) { repository.delete("card") }
        assertFalse(file.exists()); assertTrue(repository.getAll().isEmpty())
    }
    @Test fun latestUnownedFieldsComeFromPhysicalRowNotOldCache(): Unit = runBlocking {
        val (storage, repository, file) = setup(raw())
        repository.initialize()
        val newer = raw().replace("1e+05", "2e+05").replace("file:///unowned.img", "file:///newer-unowned.img")
        file.writeText(newer)
        CharacterSpeakerMigration(storage, repository).run()
        assertEquals(rewrite(newer), file.readText())
    }
    @Test fun stagedValidationFailureKeepsOriginalAndCache(): Unit = runBlocking {
        val (storage, repository, file) = setup(raw())
        val current = repository.getById("card")!!
        val planned = current.copy(characters = CharacterSpeakerNamePolicy.normalizeUnique(current.characters))
        val before = file.readBytes()
        assertThrows(IllegalStateException::class.java) { runBlocking {
            storage.rewriteEntityIfUnchanged("character_cards", "card", current, planned, CharacterCard.serializer(), {}) { _, writer -> writer.write(raw()) }
        } }
        assertArrayEquals(before, file.readBytes()); assertEquals(current, repository.getById("card"))
        assertFalse(file.parentFile!!.listFiles()!!.any { it.extension == "tmp" })
    }
    @Test fun cancelledAdmissionLeavesOriginalBytesAndCache(): Unit = runBlocking {
        val (storage, repository, file) = setup(raw())
        val current = repository.getById("card")!!
        val planned = current.copy(characters = CharacterSpeakerNamePolicy.normalizeUnique(current.characters))
        val cancelledCaller = Job().apply { cancel() }
        val before = file.readBytes()
        assertThrows(CancellationException::class.java) { runBlocking {
            storage.rewriteEntityIfUnchanged("character_cards", "card", current, planned,
                CharacterCard.serializer(), { cancelledCaller.ensureActive() }) { input, output ->
                CharacterSpeakerRawRepresentation.copy(input, output, current, planned)
            }
        } }
        assertArrayEquals(before, file.readBytes()); assertEquals(current, repository.getById("card"))
    }
    @Test fun admittedRewriteFinishesPublicationAfterCallerCancellation(): Unit = runBlocking {
        val (storage, repository, file) = setup(raw())
        val current = repository.getById("card")!!
        val planned = current.copy(characters = CharacterSpeakerNamePolicy.normalizeUnique(current.characters))
        val child = launch(Dispatchers.Default) {
            val caller = currentCoroutineContext()
            withContext(NonCancellable) {
                storage.rewriteEntityIfUnchanged("character_cards", "card", current, planned,
                    CharacterCard.serializer(), { caller.ensureActive() }) { input, output ->
                    caller.cancel()
                    CharacterSpeakerRawRepresentation.copy(input, output, current, planned)
                }
            }
        }
        child.join(); assertTrue(child.isCancelled)
        assertEquals(rewrite(raw()), file.readText())
        assertEquals(planned, storage.loadAll("character_cards", CharacterCard.serializer()).single())
        assertEquals(planned, repository.getById("card"))
    }

}
