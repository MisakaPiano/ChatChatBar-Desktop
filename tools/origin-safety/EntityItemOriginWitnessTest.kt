package com.example.chatbar.data.local

import android.content.ContextWrapper
import com.example.chatbar.data.local.entity.WorldBook
import com.example.chatbar.data.repository.WorldBookRepository
import com.example.chatbar.data.repository.CharacterRepository
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EntityItemOriginWitnessTest {
    @get:Rule val temp = TemporaryFolder()
    private inner class Fixture(val identical: Boolean = false) {
        val root = temp.newFolder()
        val storage = JsonFileStorage(object : ContextWrapper(null) { override fun getFilesDir() = root })
        val books = WorldBookRepository(storage)
        val file = File(root, "entities/world_books/w.json").apply {
            parentFile!!.mkdirs()
            val right = if (identical) "A" else "B"
            writeText("""{"id":"w","name":"W","futureRoot":{"number":2e+05},"entries":[
                {"id":"e","content":"A","future":{"owner":"left"}},
                {"id":"e","content":"$right","future":{"owner":"right"}}]}""")
        }
        fun owners(file: File = this.file, field: String = "entries"): List<String?> = storage.json
            .parseToJsonElement(file.readText()).jsonObject.getValue(field).jsonArray.map {
                it.jsonObject["future"]?.jsonObject?.get("owner")?.jsonPrimitive?.content
            }
        suspend fun source() = books.getForEdit("w")!!
        fun proof(source: EntityEditRecord<WorldBook>, vararg indices: Int?) =
            EntityItemOrigins(source.source, mapOf("/entries" to indices.toList()))
        fun noStage() = assertTrue(file.parentFile!!.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
    }

    private inner class TaskFixture {
        val root = temp.newFolder()
        val storage = JsonFileStorage(object : ContextWrapper(null) { override fun getFilesDir() = root })
        val cards = CharacterRepository(storage)
        val file = File(root, "entities/character_cards/c.json").apply {
            parentFile!!.mkdirs()
            writeText("""{"id":"c","name":"C","greeting":"Synthetic greeting","createdAt":1,"updatedAt":1,
              "futureRoot":{"number":2e+05},"characters":[{"id":"p","name":"C","future":{"owner":"person"}}],
              "pendingSpeakerRenameTasks":[{"id":"t","characterCardId":"c","expectedCardUpdatedAt":1,"createdAt":1,
                "futureTask":{"owner":"task-original"},"renames":[
                  {"characterId":"p","oldName":"A","newName":"B","future":{"owner":"left"}},
                  {"characterId":"p","oldName":"B","newName":"C","future":{"owner":"right"}}]}]}""")
        }
        suspend fun source() = cards.getForEdit("c")!!
        fun rawTasks() = storage.json.parseToJsonElement(file.readText()).jsonObject.getValue("pendingSpeakerRenameTasks").jsonArray
        fun renameOwners() = rawTasks().first().jsonObject.getValue("renames").jsonArray.map {
            it.jsonObject["future"]?.jsonObject?.get("owner")?.jsonPrimitive?.content
        }
    }

    @Test fun identicalFinalDtosRetainDifferentActualOwnersFromTheSuppliedSourceOperations(): Unit = runBlocking {
        for (retainedIndex in listOf(0, 1)) {
            val f = Fixture(); val source = f.source()
            val planned = source.value.copy(entries = listOf(source.value.entries[0].copy(content = "B")))
            f.books.saveWithItemOrigins(planned, f.proof(source, retainedIndex))
            assertEquals(listOf(if (retainedIndex == 0) "left" else "right"), f.owners())
            assertEquals(listOf("B"), f.source().value.entries.map { it.content })
            assertTrue(f.file.readText().contains("\"number\":2e+05"))
            f.noStage()
        }
    }

    @Test fun modeledIdenticalReorderUsesPositionsRatherThanInventingAContentMatch(): Unit = runBlocking {
        val f = Fixture(identical = true); val source = f.source()
        f.books.saveWithItemOrigins(source.value, f.proof(source, 1, 0))
        assertEquals(listOf("right", "left"), f.owners())
        assertEquals(source.value, f.source().value.copy(updatedAt = source.value.updatedAt))
    }

    @Test fun unchangedDtoFastPathsDoNotIgnoreExplicitReorderWhenMaterializationIsDisabled(): Unit = runBlocking {
        val f = Fixture(identical = true); val source = f.source(); val original = f.file.readBytes()
        val output = temp.newFile()
        output.outputStream().use {
            PreservedEntityJson.rewriteWithRemappedItemIds(f.file, it, source.value, source.value,
                WorldBook.serializer(), f.storage.json, emptyMap(), itemOrigins = f.proof(source, 1, 0))
        }
        assertEquals(listOf("right", "left"), f.owners(output))
        assertArrayEquals(original, f.file.readBytes())
    }

    @Test fun genuinelyNewRepeatedIdDoesNotInheritTheRetainedOriginalsPayload(): Unit = runBlocking {
        val f = Fixture(); val source = f.source()
        val planned = source.value.copy(entries = listOf(source.value.entries[0].copy(content = "new"), source.value.entries[0]))
        f.books.saveWithItemOrigins(planned, f.proof(source, null, 0))
        assertEquals(listOf(null, "left"), f.owners())
        assertFalse(f.file.readText().contains("\"right\""))
    }

    @Test fun unknownOnlySourceChangeInvalidatesTheProofEvenWhenTheDtoHasNotChanged(): Unit = runBlocking {
        val f = Fixture(); val source = f.source()
        f.file.writeText(f.file.readText().replace("\"left\"", "\"changed outside editor\""))
        val changed = f.file.readBytes(); val current = f.source()
        assertEquals(source.value, current.value)
        assertNotEquals(source.source.rawSha256, current.source.rawSha256)
        val failure = runCatching { f.books.saveWithItemOrigins(source.value.copy(name = "stale"), f.proof(source, 0, 1)) }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertArrayEquals(changed, f.file.readBytes()); f.noStage()
    }

    @Test fun invalidRepeatedOutOfRangeWrongSizeOrUnknownPathOriginsCannotPublish(): Unit = runBlocking {
        val f = Fixture(); val source = f.source(); val original = f.file.readBytes()
        val plans = listOf(
            f.proof(source, 0, 0), f.proof(source, 0, 2), f.proof(source, 0),
            EntityItemOrigins(source.source, mapOf("/not-a-modeled-list" to listOf(0, 1)))
        )
        for (proof in plans) {
            assertTrue(runCatching { f.books.saveWithItemOrigins(source.value.copy(name = "invalid"), proof) }.exceptionOrNull() is IOException)
            assertArrayEquals(original, f.file.readBytes()); f.noStage()
        }
        assertEquals(source.value, f.source().value)
    }

    @Test fun sourceRecordTypeAndIdentityCannotBeBorrowedForAnOtherwiseValidIndexList(): Unit = runBlocking {
        val f = Fixture(); val source = f.source(); val original = f.file.readBytes()
        for (other in listOf(source.source.copy(id = "another"), source.source.copy(entityType = "character_cards"))) {
            val proof = EntityItemOrigins(other, mapOf("/entries" to listOf(0, 1)))
            assertTrue(runCatching { f.books.saveWithItemOrigins(source.value.copy(name = "invalid"), proof) }.exceptionOrNull() is IOException)
            assertArrayEquals(original, f.file.readBytes()); f.noStage()
        }
    }

    @Test fun aDeletedSourceIsNotSilentlyRecreatedFromOnlyTheTypedDto(): Unit = runBlocking {
        val f = Fixture(); val source = f.source(); assertTrue(f.file.delete())
        assertTrue(runCatching { f.books.saveWithItemOrigins(source.value, f.proof(source, 0, 1)) }.exceptionOrNull() is IOException)
        assertFalse(f.file.exists()); f.noStage()
    }

    @Test fun aRetainedItemCannotBorrowAnotherDeclaredIdentity(): Unit = runBlocking {
        val f = Fixture(); val source = f.source(); val original = f.file.readBytes()
        val planned = source.value.copy(entries = listOf(source.value.entries[0].copy(id = "another identity")))
        assertTrue(runCatching { f.books.saveWithItemOrigins(planned, f.proof(source, 0)) }.exceptionOrNull() is IOException)
        assertArrayEquals(original, f.file.readBytes()); f.noStage()
    }

    @Test fun callerMutationWhileWaitingForTheStorageLockCannotChangeTheCapturedOrigins(): Unit = runBlocking {
        withTimeout(10_000) {
            val f = Fixture(); val source = f.source()
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            val holder = launch {
                f.storage.withEntityRepresentations(setOf("world_books")) {
                    entered.complete(Unit); release.await()
                }
            }
            entered.await()
            val indices = mutableListOf<Int?>(0)
            val proof = EntityItemOrigins(source.source, mapOf("/entries" to indices))
            val saving = launch(start = CoroutineStart.UNDISPATCHED) {
                f.books.saveWithItemOrigins(source.value.copy(entries = listOf(source.value.entries[0].copy(content = "B"))), proof)
            }
            indices[0] = 1
            release.complete(Unit); saving.join(); holder.join()
            assertEquals(listOf("left"), f.owners()); f.noStage()
        }
    }

    @Test fun callerMutationOfThePlannedItemsCannotDetachTheCapturedOriginsFromTheirItems(): Unit = runBlocking {
        withTimeout(10_000) {
            val f = Fixture(); val source = f.source()
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            val holder = launch {
                f.storage.withEntityRepresentations(setOf("world_books")) {
                    entered.complete(Unit); release.await()
                }
            }
            entered.await()
            val plannedItems = mutableListOf(source.value.entries[0].copy(content = "edited first"), source.value.entries[1])
            val saving = launch(start = CoroutineStart.UNDISPATCHED) {
                f.books.saveWithItemOrigins(source.value.copy(entries = plannedItems), f.proof(source, 0, 1))
            }
            plannedItems.reverse()
            release.complete(Unit); saving.join(); holder.join()
            assertEquals("Planned items and their origins must be captured together",
                listOf("edited first", "B"), f.source().value.entries.map { it.content })
            assertEquals(listOf("left", "right"), f.owners()); f.noStage()
        }
    }

    @Test fun firstItemCanBeAddedWhenTheOldEmptyArrayWasOmittedOrExplicit(): Unit = runBlocking {
        for (entriesField in listOf("", ",\"entries\":[]")) {
            val f = Fixture()
            f.file.writeText("""{"id":"w","name":"W","futureRoot":{"number":2e+05}$entriesField}""")
            val source = f.source(); assertTrue(source.value.entries.isEmpty())
            val planned = source.value.copy(entries = listOf(com.example.chatbar.data.local.entity.WorldBookEntry("new", content = "new first item")))
            f.books.saveWithItemOrigins(planned, f.proof(source, null))
            assertEquals(listOf("new first item"), f.source().value.entries.map { it.content })
            assertEquals(listOf<String?>(null), f.owners())
            assertTrue(f.file.readText().contains("\"number\":2e+05")); f.noStage()
        }
    }

    @Test fun anOmittedEmptyArrayCannotInventANonexistentOriginalItem(): Unit = runBlocking {
        val f = Fixture()
        f.file.writeText("""{"id":"w","name":"W","futureRoot":{"number":2e+05}}""")
        val source = f.source(); val original = f.file.readBytes()
        val planned = source.value.copy(entries = listOf(com.example.chatbar.data.local.entity.WorldBookEntry("new")))
        assertTrue(runCatching { f.books.saveWithItemOrigins(planned, f.proof(source, 0)) }.exceptionOrNull() is IOException)
        assertArrayEquals(original, f.file.readBytes()); f.noStage()
    }

    @Test fun aNewPersonCanBeAddedToAnOmittedDefaultCharacterList(): Unit = runBlocking {
        val f = Fixture(); val cards = CharacterRepository(f.storage)
        val file = File(f.root, "entities/character_cards/c.json").apply {
            parentFile!!.mkdirs()
            writeText("""{"id":"c","name":"C","greeting":"Synthetic greeting","createdAt":1,"updatedAt":1,"futureRoot":{"number":2e+05}}""")
        }
        val source = cards.getForEdit("c")!!
        val planned = source.value.copy(characters = listOf(com.example.chatbar.data.local.entity.CharacterInfo("p", "P")))
        cards.saveWithItemOrigins(planned, EntityItemOrigins(source.source, mapOf("/characters" to listOf(null))))
        assertEquals(listOf("P"), cards.getForEdit("c")!!.value.characters.map { it.name })
        assertEquals(listOf<String?>(null), f.owners(file, "characters"))
        assertTrue(file.readText().contains("\"number\":2e+05"))
    }

    @Test fun aNewNestedRenameListConsumesOnlyNewOriginsAndKeepsExistingPersonPayload(): Unit = runBlocking {
        val f = Fixture(); val cards = CharacterRepository(f.storage)
        val file = File(f.root, "entities/character_cards/c.json").apply {
            parentFile!!.mkdirs()
            writeText("""{"id":"c","name":"C","greeting":"Synthetic greeting","createdAt":1,"updatedAt":1,"futureRoot":{"number":2e+05},
              "characters":[{"id":"p","name":"A","future":{"owner":"left"}}]}""")
        }
        val source = cards.getForEdit("c")!!
        val rename = com.example.chatbar.data.local.entity.SpeakerTagRename("p", "A", "B")
        val task = com.example.chatbar.data.local.entity.SpeakerTagRenameTask("t", "c", 1, listOf(rename), 1)
        val planned = source.value.copy(characters = listOf(source.value.characters.single().copy(name = "B")), pendingSpeakerRenameTasks = listOf(task))
        cards.saveWithItemOrigins(planned, EntityItemOrigins(source.source, mapOf(
            "/characters" to listOf(0), "/pendingSpeakerRenameTasks" to listOf(null),
            "/pendingSpeakerRenameTasks/0/renames" to listOf(null)
        )))
        assertEquals(listOf(task), cards.getForEdit("c")!!.value.pendingSpeakerRenameTasks)
        assertEquals(listOf("left"), f.owners(file, "characters"))
        assertTrue(file.readText().contains("\"number\":2e+05"))
    }

    @Test fun aNewParentInsideAnExistingArrayValidatesItsNestedNewItemOrigins(): Unit = runBlocking {
        val f = TaskFixture(); val source = f.source()
        val originalTask = source.value.pendingSpeakerRenameTasks.single()
        val nextTask = originalTask.copy(id = "new-task", expectedCardUpdatedAt = 2, createdAt = 2,
            renames = listOf(com.example.chatbar.data.local.entity.SpeakerTagRename("p", "C", "D")))
        val planned = source.value.copy(updatedAt = 2,
            characters = listOf(source.value.characters.single().copy(name = "D")),
            pendingSpeakerRenameTasks = listOf(originalTask, nextTask))
        f.cards.saveWithItemOrigins(planned, EntityItemOrigins(source.source, mapOf(
            "/characters" to listOf(0), "/pendingSpeakerRenameTasks" to listOf(0, null),
            "/pendingSpeakerRenameTasks/1/renames" to listOf(null)
        )))
        assertEquals(listOf("t", "new-task"), f.source().value.pendingSpeakerRenameTasks.map { it.id })
        assertEquals(listOf("left", "right"), f.renameOwners())
        assertNull(f.rawTasks()[1].jsonObject["futureTask"])
        assertTrue(f.file.readText().contains("\"number\":2e+05"))
    }

    @Test fun clearingAnEncodeDefaultNeverArrayAcceptsAnEmptyProofWithoutRecreatingTheField(): Unit = runBlocking {
        val f = TaskFixture(); val source = f.source()
        val planned = source.value.copy(updatedAt = 2, pendingSpeakerRenameTasks = emptyList())
        f.cards.saveWithItemOrigins(planned, EntityItemOrigins(source.source,
            mapOf("/pendingSpeakerRenameTasks" to emptyList())))
        assertTrue(f.source().value.pendingSpeakerRenameTasks.isEmpty())
        val raw = f.storage.json.parseToJsonElement(f.file.readText()).jsonObject
        assertFalse(raw.containsKey("pendingSpeakerRenameTasks"))
        assertEquals("person", raw.getValue("characters").jsonArray.single().jsonObject.getValue("future").jsonObject.getValue("owner").jsonPrimitive.content)
        assertTrue(f.file.readText().contains("\"number\":2e+05"))
    }

    @Test fun valueEqualityCannotProveTheOwnerOfANonIdRenameItemEither(): Unit = runBlocking {
        val f = TaskFixture(); val source = f.source(); val original = f.file.readBytes()
        val task = source.value.pendingSpeakerRenameTasks.single()
        val edited = task.renames.first().copy(oldName = "B", newName = "C")
        val planned = source.value.copy(pendingSpeakerRenameTasks = listOf(task.copy(renames = listOf(edited))))
        val failure = runCatching { f.cards.save(planned) }.exceptionOrNull()
        assertTrue("Without an item witness, equal rename values cannot prove ownership: actual=${f.renameOwners()}", failure is IOException)
        assertArrayEquals(original, f.file.readBytes())
    }

    @Test fun explicitNestedOriginsPreserveAnEditedNonIdItemAndItsActualOwner(): Unit = runBlocking {
        val f = TaskFixture(); val source = f.source(); val task = source.value.pendingSpeakerRenameTasks.single()
        val edited = task.renames.first().copy(oldName = "B", newName = "C")
        val planned = source.value.copy(pendingSpeakerRenameTasks = listOf(task.copy(renames = listOf(edited))))
        f.cards.saveWithItemOrigins(planned, EntityItemOrigins(source.source, mapOf(
            "/pendingSpeakerRenameTasks" to listOf(0), "/pendingSpeakerRenameTasks/0/renames" to listOf(0)
        )))
        assertEquals(listOf("left"), f.renameOwners())
        assertEquals(listOf(edited), f.source().value.pendingSpeakerRenameTasks.single().renames)
    }

    @Test fun declaredUniqueParentIdentityCanResolveANestedProofWithoutAnExtraParentProof(): Unit = runBlocking {
        val f = TaskFixture(); val source = f.source(); val task = source.value.pendingSpeakerRenameTasks.single()
        val next = task.copy(id = "new", expectedCardUpdatedAt = 2, createdAt = 2,
            renames = listOf(com.example.chatbar.data.local.entity.SpeakerTagRename("p", "C", "D")))
        val planned = source.value.copy(updatedAt = 2,
            characters = listOf(source.value.characters.single().copy(name = "D")),
            pendingSpeakerRenameTasks = listOf(task, next))
        f.cards.saveWithItemOrigins(planned, EntityItemOrigins(source.source,
            mapOf("/pendingSpeakerRenameTasks/1/renames" to listOf(null))))
        assertEquals(listOf("t", "new"), f.source().value.pendingSpeakerRenameTasks.map { it.id })
        assertEquals(listOf("left", "right"), f.renameOwners())
        assertNull(f.rawTasks()[1].jsonObject["futureTask"])
    }

    @Test fun anEmptyNestedProofCannotInventAParentAfterTheWholeParentListIsRemoved(): Unit = runBlocking {
        val f = TaskFixture(); val source = f.source(); val original = f.file.readBytes()
        val planned = source.value.copy(pendingSpeakerRenameTasks = emptyList())
        val proof = EntityItemOrigins(source.source, mapOf("/pendingSpeakerRenameTasks/0/renames" to emptyList()))
        assertTrue(runCatching { f.cards.saveWithItemOrigins(planned, proof) }.exceptionOrNull() is IOException)
        assertArrayEquals(original, f.file.readBytes())
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Serializable private data class NonEmptyDefault(
        val id: String,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        val entries: List<com.example.chatbar.data.local.entity.WorldBookEntry> =
            listOf(com.example.chatbar.data.local.entity.WorldBookEntry("e", content = "default"))
    )

    @Test fun anOmittedNonemptyDefaultCannotBeMisinterpretedAsAnEmptyLogicalArray() {
        val f = Fixture()
        f.file.writeText("""{"id":"w","entries":[{"id":"e","content":"default","future":{"owner":"retained"}}]}""")
        val original = f.file.readBytes()
        val value = f.storage.json.decodeFromString(NonEmptyDefault.serializer(), f.file.readText())
        val copy = temp.newFile()
        copy.outputStream().use { PreservedEntityJson.rewrite(f.file, it, value, value, NonEmptyDefault.serializer(), f.storage.json) }
        assertArrayEquals(original, copy.readBytes())
        val proof = EntityItemOrigins(EntityEditSource("world_books", "w", PreservedEntityJson.rawHash(f.file)),
            mapOf("/entries" to emptyList()))
        val output = temp.newFile()
        val failure = runCatching { output.outputStream().use {
            PreservedEntityJson.rewriteWithRemappedItemIds(f.file, it, value, value, NonEmptyDefault.serializer(),
                f.storage.json, emptyMap(), itemOrigins = proof)
        } }.exceptionOrNull()
        assertTrue("An empty proof cannot erase the implicit default's actual item", failure is IllegalArgumentException)
        assertArrayEquals(original, f.file.readBytes())
    }

    @Test fun characterPersonEditsUseTheSameVersionBoundMechanism(): Unit = runBlocking {
        val f = Fixture(); val cards = CharacterRepository(f.storage)
        val file = File(f.root, "entities/character_cards/c.json").apply {
            parentFile!!.mkdirs()
            writeText("""{"id":"c","name":"C","greeting":"Synthetic greeting","createdAt":1,"updatedAt":1,"characters":[
                {"id":"p","name":"A","future":{"owner":"left"}},
                {"id":"p","name":"B","future":{"owner":"right"}}]}""")
        }
        val source = cards.getForEdit("c")!!
        val planned = source.value.copy(characters = listOf(source.value.characters[0].copy(name = "B")))
        cards.saveWithItemOrigins(planned, EntityItemOrigins(source.source, mapOf("/characters" to listOf(0))))
        assertEquals(listOf("left"), f.owners(file, "characters"))
        assertEquals(listOf("B"), cards.getForEdit("c")!!.value.characters.map { it.name })
    }
}
