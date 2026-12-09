package com.example.chatbar.data.local

import com.example.chatbar.data.local.entity.*
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlinx.coroutines.CancellationException

class PreservedEntityJsonTest {
    @get:Rule val temp = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }
    private fun file(raw: String) = temp.newFile().apply { writeText(raw, Charsets.UTF_8) }
    private fun card(people: String = "[]", extra: String = "") = """{
      "id":"card", "name":"Synthetic card", "createdAt":1, "updatedAt":1,
      "characters":$people,
      "f\u0075tureRoot" : {"number":2e+05, "escaped":"\u0041"}$extra
    }"""
    private fun <T> edit(source: File, serializer: KSerializer<T>, change: (T) -> T): File {
        val current = json.decodeFromString(serializer, source.readText(Charsets.UTF_8))
        val planned = change(current)
        return temp.newFile().also { result ->
            result.outputStream().use { PreservedEntityJson.rewrite(source, it, current, planned, serializer, json) }
            assertEquals(planned, json.decodeFromString(serializer, result.readText(Charsets.UTF_8)))
        }
    }

    @Test fun rootEditKeepsUnownedValueAndEscapedFieldNameBytes() {
        val source = file(card())
        val before = source.readBytes()
        val result = edit(source, CharacterCard.serializer()) { it.copy(name = "Edited title") }
        assertTrue(result.readText().contains("\"f\\u0075tureRoot\" : {\"number\":2e+05, \"escaped\":\"\\u0041\"}"))
        assertArrayEquals(before, source.readBytes())
    }

    @Test fun reorderEditDeletionAndNewIdentityDoNotMoveExtensionOwnership() {
        val source = file(card("""[
          {"id":"a","name":"A","futurePerson":{"owner":"a"}},
          {"id":"b","name":"B","futurePerson":{"owner":"b","number":1e+05}}
        ]"""))
        val result = edit(source, CharacterCard.serializer()) { current ->
            current.copy(characters = listOf(current.characters[1].copy(name = "B edited"), CharacterInfo("c", "C")))
        }
        val people = json.parseToJsonElement(result.readText()).jsonObject.getValue("characters").jsonArray
        assertEquals("b", people[0].jsonObject.getValue("futurePerson").jsonObject.getValue("owner").jsonPrimitive.content)
        assertNull(people[1].jsonObject["futurePerson"])
        assertFalse(result.readText().contains("\"owner\":\"a\""))
        assertTrue(result.readText().contains("\"number\":1e+05"))
    }

    @Test fun aliasAndNeverEncodedDefaultsCanBeResetAndChangedAgain() {
        val source = file(card("""[{"id":"a","name":"A","desktopEnabled":false,
          "unifiedInfo":"old setting","futurePerson":{"escaped":"\u0041"}}]"""))
        val reset = edit(source, CharacterCard.serializer()) {
            it.copy(characters = it.characters.map { person -> person.copy(enabled = true, unifiedInfo = "") })
        }
        val person = json.parseToJsonElement(reset.readText()).jsonObject.getValue("characters").jsonArray.single().jsonObject
        assertFalse(person.containsKey("desktopEnabled"))
        assertFalse(person.containsKey("enabled"))
        assertFalse(person.containsKey("unifiedInfo"))
        val disabled = edit(reset, CharacterCard.serializer()) {
            it.copy(characters = it.characters.map { person -> person.copy(enabled = false) })
        }
        assertFalse(json.decodeFromString(CharacterCard.serializer(), disabled.readText()).characters.single().enabled)
        assertTrue(disabled.readText().contains("\"escaped\":\"\\u0041\""))
    }

    @Test fun unchangedRepresentationIsByteIdenticalIncludingWhitespace() {
        val source = file(" \r\n" + card("""[{"id":"a","name":"A","extensions":"opaque id path"}]""") + "\r\n \t")
        val result = edit(source, CharacterCard.serializer()) { it.copy() }
        assertArrayEquals(source.readBytes(), result.readBytes())
    }

    @Test fun ambiguousChangedDuplicateIdentityRefusesWithoutTouchingOriginal() {
        val source = file("""{"id":"book","name":"Book","entries":[
          {"id":"duplicate","content":"one","future":{"owner":"one"}},
          {"id":"duplicate","content":"two","future":{"owner":"two"}}]}""")
        val before = source.readBytes()
        val error = runCatching { edit(source, WorldBook.serializer()) {
            it.copy(entries = listOf(it.entries[0].copy(content = "ambiguous edit"), it.entries[1]))
        } }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertArrayEquals(before, source.readBytes())
        // Deleting the first item keeps a uniquely unchanged second object; no
        // global UUID or duplicate-ID ban is introduced by representation editing.
        val deletion = edit(source, WorldBook.serializer()) { it.copy(entries = listOf(it.entries[1])) }
        assertEquals("two", json.parseToJsonElement(deletion.readText()).jsonObject.getValue("entries")
            .jsonArray.single().jsonObject.getValue("future").jsonObject.getValue("owner").jsonPrimitive.content)
    }

    @Serializable private data class EntryMap(val values: Map<String, WorldBookEntry>)
    @Test fun mapEditsRetainNestedUnknownFieldsAndRemoveDeletedKeys() {
        val source = file("""{"values":{
          "keep":{"id":"a","content":"old","future":{"escaped":"\u0041"}},
          "remove":{"id":"b","content":"gone","future":{"owner":"b"}}}}""")
        val result = edit(source, EntryMap.serializer()) {
            EntryMap(mapOf("keep" to it.values.getValue("keep").copy(content = "new"), "add" to WorldBookEntry("c")))
        }
        val values = json.parseToJsonElement(result.readText()).jsonObject.getValue("values").jsonObject
        assertNull(values["remove"])
        assertNotNull(values.getValue("keep").jsonObject["future"])
        assertNull(values.getValue("add").jsonObject["future"])
        assertTrue(result.readText().contains("\"escaped\":\"\\u0041\""))
    }

    @Test fun largeUnownedUtf8AndInlineExtractionKeepExactValueBytes() {
        val huge = "夏".repeat(350_000) + "\\u0041"
        val source = file(card(extra = ",\"futureHuge\":\"$huge\""))
        val result = edit(source, CharacterCard.serializer()) { it.copy(name = "Changed") }
        fun fieldHash(input: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val sink = object : OutputStream() {
                override fun write(b: Int) { digest.update(b.toByte()) }
                override fun write(b: ByteArray, off: Int, len: Int) { digest.update(b, off, len) }
            }
            PreservedEntityJson.copyField(input, "futureHuge", CharacterCard.serializer().descriptor, sink, json)
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
        assertEquals(fieldHash(source), fieldHash(result))
        val inline = """{"id":"w","name":"Book","future":{"number":1e+05,"escaped":"\u0041"}}"""
        val card = file(card(extra = ",\"characterBook\":$inline"))
        val copied = temp.newFile()
        copied.outputStream().use { PreservedEntityJson.copyField(card, "characterBook", CharacterCard.serializer().descriptor, it, json) }
        assertArrayEquals(inline.toByteArray(), copied.readBytes())
    }

    @Test fun invalidUnownedUtf8IsRejectedBeforeAnyPublication() {
        val source = temp.newFile().apply { writeBytes(("{\"id\":\"card\",\"name\":\"Card\",\"createdAt\":1,\"updatedAt\":1,\"unknown\":\"".toByteArray() + byteArrayOf(0xff.toByte()) + "\"}".toByteArray())) }
        val before = source.readBytes()
        val card = CharacterCard("card", "Card", createdAt = 1, updatedAt = 1)
        val result = temp.newFile()
        assertTrue(runCatching { result.outputStream().use { PreservedEntityJson.rewrite(source, it, card, card.copy(name = "Edited"), CharacterCard.serializer(), json) } }.exceptionOrNull() is IllegalArgumentException)
        assertArrayEquals(before, source.readBytes())
    }

    @Test fun cancellationAfterActualReadProgressLeavesSourceAndNoPublishedOutput() {
        val source = file(card(extra = ",\"large\":\"${"x".repeat(400_000)}\""))
        val before = source.readBytes()
        val current = json.decodeFromString(CharacterCard.serializer(), source.readText())
        val result = temp.newFile(); var checks = 0
        val error = runCatching { result.outputStream().use {
            PreservedEntityJson.rewrite(source, it, current, current.copy(name = "Edit"), CharacterCard.serializer(), json) {
                if (++checks == 3) throw CancellationException("synthetic after actual read chunks")
            }
        } }.exceptionOrNull()
        assertTrue(error is CancellationException)
        assertEquals(3, checks)
        assertEquals(0L, result.length())
        assertArrayEquals(before, source.readBytes())
    }

    @Test fun cancellationDuringStagingDoesNotTouchTheSource() {
        val source = file(card(extra = ",\"large\":\"${"x".repeat(400_000)}\""))
        val before = source.readBytes()
        val current = json.decodeFromString(CharacterCard.serializer(), source.readText())
        val result = temp.newFile()
        val error = runCatching { result.outputStream().use {
            PreservedEntityJson.rewrite(source, it, current, current.copy(name = "Edit"), CharacterCard.serializer(), json) {
                if (result.length() > 0) throw CancellationException("synthetic during stage")
            }
        } }.exceptionOrNull()
        assertTrue(error is CancellationException)
        assertTrue(result.length() > 0)
        assertArrayEquals(before, source.readBytes())
    }

    @Test fun explicitCopyCorrespondenceKeepsDistinctDuplicateEntryPayloads() {
        val source = file("""{"id":"book","name":"Book","futureBook":{"raw":2e+05},"entries":[
          {"id":"same","content":"one","futureEntry":{"owner":"one","raw":"\u0041"}},
          {"id":"same","content":"two","futureEntry":{"owner":"two"}}]}""")
        val before = source.readBytes()
        val current = json.decodeFromString(WorldBook.serializer(), source.readText())
        val planned = current.copy(id = "copy", entries = current.entries.mapIndexed { i, entry -> entry.copy(id = "copy-$i") })
        val output = temp.newFile()
        output.outputStream().use {
            PreservedEntityJson.rewriteWithRemappedItemIds(source, it, current, planned, WorldBook.serializer(), json,
                mapOf("/entries" to listOf("same" to "copy-0", "same" to "copy-1")))
        }
        assertEquals(planned, json.decodeFromString(WorldBook.serializer(), output.readText()))
        val entries = json.parseToJsonElement(output.readText()).jsonObject.getValue("entries").jsonArray
        assertEquals(listOf("one", "two"), entries.map { it.jsonObject.getValue("futureEntry").jsonObject.getValue("owner").jsonPrimitive.content })
        assertTrue(output.readText().contains("\"raw\":\"\\u0041\""))
        assertEquals(PreservedEntityJson.unownedFingerprint(source, WorldBook.serializer().descriptor, json),
            PreservedEntityJson.unownedFingerprint(output, WorldBook.serializer().descriptor, json))
        val wrong = temp.newFile()
        assertTrue(runCatching { wrong.outputStream().use {
            PreservedEntityJson.rewriteWithRemappedItemIds(source, it, current, planned, WorldBook.serializer(), json,
                mapOf("/entries" to listOf("wrong" to "copy-0", "same" to "copy-1")))
        } }.exceptionOrNull() is IllegalArgumentException)
        assertArrayEquals(before, source.readBytes())
    }

    @Test fun unownedFingerprintSeparatesPayloadAndOwnershipButNotOwnedMetadata() {
        fun book(a: String, b: String, id: String = "book", timestamp: Int = 1) = file("""{
          "id":"$id","name":"Book","updatedAt":$timestamp,"entries":[
          {"id":"a","future":{"raw":$a}},{"id":"b","future":{"raw":$b}}]}""")
        fun hash(f: File) = PreservedEntityJson.unownedFingerprint(f, WorldBook.serializer().descriptor, json)
        assertEquals(hash(book("1e+05", "2")), hash(book("1e+05", "2", "copy", 9)))
        assertNotEquals(hash(book("1e+05", "2")), hash(book("2", "1e+05")))
        assertNotEquals(hash(book("1e+05", "2")), hash(book("100000", "2")))
    }

    @Test fun deepUnownedPayloadIsPreservedWithoutAddingASaveDepthLimit() {
        val deep = "[".repeat(600) + "{\"literal\":\"id/filePath\",\"raw\":2e+05}" + "]".repeat(600)
        val source = file(card(extra = ",\"deepFuture\":$deep"))
        val current = CharacterCard("card", "Synthetic card", createdAt = 1, updatedAt = 1)
        val output = temp.newFile()
        output.outputStream().use { PreservedEntityJson.rewrite(source, it, current, current.copy(name = "Edited"), CharacterCard.serializer(), json) }
        assertTrue(output.readText().contains("\"deepFuture\":$deep"))
        assertEquals(PreservedEntityJson.unownedFingerprint(source, CharacterCard.serializer().descriptor, json),
            PreservedEntityJson.unownedFingerprint(output, CharacterCard.serializer().descriptor, json))
    }
}
