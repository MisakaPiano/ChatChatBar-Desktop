package com.example.chatbar.domain.card

import android.content.ContextWrapper
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.repository.CharacterRepository
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RepeatedCharacterItemOriginTest {
    @get:Rule val temp = TemporaryFolder()
    private inner class Fixture {
        val root = temp.newFolder()
        val storage = JsonFileStorage(object : ContextWrapper(null) { override fun getFilesDir() = root })
        val cards = CharacterRepository(storage)
        val file = File(root, "entities/character_cards/c.json").apply {
            parentFile!!.mkdirs()
            writeText("""{"id":"c","name":"Synthetic","greeting":"Synthetic greeting","createdAt":1,"updatedAt":1,
              "characters":[{"id":"e","name":"Left","future":{"owner":"left"}},
              {"id":"e","name":"Right","future":{"owner":"right"}}]}""")
        }
        fun owners(): List<String> = storage.json.parseToJsonElement(file.readText()).jsonObject.getValue("characters")
            .jsonArray.map { it.jsonObject.getValue("future").jsonObject.getValue("owner").jsonPrimitive.content }
    }

    @Test fun editedFirstPersonCannotAcquireTheDeletedPersonsUnknownData(): Unit = runBlocking {
        val f = Fixture(); val original = f.file.readBytes()
        val card = f.cards.getById("c", requireReadable = true)!!
        val planned = card.copy(characters = listOf(card.characters[0].copy(name = "Right")))
        val failure = runCatching { f.cards.save(planned) }.exceptionOrNull()
        assertTrue("Unproven person edit must not publish deleted owner: actual=${f.owners()}", failure is IOException)
        assertArrayEquals(original, f.file.readBytes())
        assertEquals(listOf("left", "right"), f.owners())
    }

    @Test fun titleOnlyChangeKeepsBothOldPeopleAndTheirOwnPayload(): Unit = runBlocking {
        val f = Fixture()
        val card = f.cards.getById("c", requireReadable = true)!!
        f.cards.save(card.copy(name = "Renamed card"))
        assertEquals("Renamed card", f.cards.getById("c", requireReadable = true)!!.name)
        assertEquals(listOf("left", "right"), f.owners())
    }
}
