package com.example.chatbar.desktop

import com.example.chatbar.data.local.entity.*
import com.example.chatbar.desktop.security.InMemoryDesktopSecretStore
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.*
import kotlin.test.*

class DesktopIndexLongPathTest {
    private class Fixture(val base: Path) {
        val container = DesktopAppContainer(DesktopDataRootResolution.Resolved(base,
            DesktopDataRootProvenance.CLI_OVERRIDE, base.parent.resolve("bootstrap.json")),
            secretStoreFactory = { InMemoryDesktopSecretStore() }, bundledAssets = { """{"entries":[]}""".toByteArray() })
        val root get() = container.appDataRoot
        val storage get() = container.jsonFileStorage
        val card = CharacterCard.create("Synthetic").copy(id = "card", customDocuments = listOf(
            DocumentInfo("doc", "doc.txt", "documents/doc.txt", "txt", 1)))
        val config = EmbeddingConfig("default", "Synthetic", "https://invalid.example/v1", "", "test", 2)
        lateinit var owner: DesktopDataRootOwnership
        suspend fun seed() {
            container.characterRepository.save(card)
            storage.saveEntity("embedding_model_config", "default", config, EmbeddingConfig.serializer())
            Files.createDirectories(root.resolve("documents")); Files.writeString(root.resolve("documents/doc.txt"), "# A\nSynthetic alpha.\n# B\nSynthetic beta.")
            owner = assertIs<DesktopDataRootOwnershipResult.Acquired>(DesktopDataRootOwnership.acquire(container.resolvedRoot)).ownership
        }
        fun service(gateway: DesktopIndexEmbeddingGateway = DesktopIndexEmbeddingGateway { it.pieces.map { listOf(1f, 0f) } },
            journal: DesktopIndexCommitJournal = DesktopIndexCommitJournal(root)) = DesktopDocumentIndexService(
            root, storage, container.characterRepository, container.dataOperationCoordinator, container.taskRuntime, gateway, journal = journal)
        suspend fun close() { try { container.close() } finally { owner.close() } }
    }

    private fun isolated(test: suspend (Path) -> Unit) = runBlocking {
        org.junit.Assume.assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val parent = Files.createTempDirectory("idx-")
        try { test(parent) } finally {
            Files.walk(parent).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
        }
    }

    private fun rootOfLength(parent: Path, length: Int): Path {
        val count = length - parent.toString().length - 1
        require(count in 1..240)
        return Files.createDirectory(parent.resolve("索".repeat(count)))
    }

    private suspend fun publish(root: Path, long: Boolean) {
        val f = Fixture(root)
        f.seed()
        try {
            val result = f.service().index("card", "doc")
            assertEquals(2, result.chunks)
            val card = assertNotNull(f.container.characterRepository.getById("card"))
            assertEquals("INDEXED", card.customDocuments.single().ragStatus)
            val chunks = Files.list(root.resolve("entities/vector_chunks")).use { it.toList() }
            assertEquals(2, chunks.size)
            println("live vector lengths " + chunks.map { it.toString().length })
            assertTrue(chunks.all { Files.size(it) > 0 && (it.toString().length >= 260) == long })
            val matches = assertIs<DesktopDocumentRagResult.Available>(f.container.documentRagReader.retrieve(
                card, listOf(1f, 0f), DesktopRagEmbeddingIdentity.from(f.config)))
            assertEquals(2, matches.matches.size)
            assertFalse(DesktopIndexCommitJournal(root).hasPending())
        } finally { f.close() }
    }

    @Test fun shortPublication() = isolated { publish(Files.createDirectory(it.resolve("short")), false) }
    @Test fun longPublication() = isolated { publish(rootOfLength(it, 201), true) }

    @Test fun interruptedStartup() = isolated { parent ->
        val f = Fixture(Files.createDirectory(parent.resolve("seed")))
        f.seed()
        val relative = "entities/character_cards/card.json"
        val home = "backups/.restore-document-index.tmp"
        val old = Files.readAllBytes(f.root.resolve(relative))
        val next = f.storage.json.encodeToString(CharacterCard.serializer(), f.card.copy(name = "next")).toByteArray()
        val saved = Files.createDirectory(parent.resolve("saved"))
        try {
            val journal = DesktopIndexCommitJournal(f.root) {
                val active = Files.newDirectoryStream(f.root.resolve(home), "active-*").use { it.single() }
                Files.list(active).use { entries -> entries.forEach { Files.copy(it, saved.resolve(it.fileName)) } }
                assertContentEquals(next, Files.readAllBytes(f.root.resolve(relative)))
                error("captured after live write")
            }
            assertEquals("captured after live write", assertFailsWith<IllegalStateException> {
                journal.commit(mapOf(relative to next))
            }.message)
        } finally { f.close() }

        // Replay the actual interrupted bytes with long intent alone, then long entities and intent.
        for (length in listOf(180, 252)) {
            val root = rootOfLength(parent, length)
            val active = Files.createDirectories(root.resolve(home).resolve("active-" + java.util.UUID.randomUUID()))
            Files.list(saved).use { entries -> entries.forEach { Files.copy(it, active.resolve(it.fileName)) } }
            val file = root.resolve(relative)
            Files.createDirectories(file.parent)
            Files.write(file, next)
            assertTrue(DesktopIndexCommitJournal(root).hasPending())
            val resolved = DesktopDataRootResolution.Resolved(root, DesktopDataRootProvenance.CLI_OVERRIDE, parent.resolve("bootstrap.json"))
            val gate = DesktopStartupGate(select = { DesktopStartupRootSelection.Selected(resolved) }, presenter = {})
            println("startup root=$length intent=" + active.resolve("intent.json").toString().length)
            var entered = false
            gate.run {
                assertContentEquals(old, Files.readAllBytes(file))
                assertFalse(DesktopIndexCommitJournal(root).hasPending())
                entered = true
            }
            assertTrue(entered)
            Files.move(Files.newDirectoryStream(root.resolve(home), "done-*").use { it.single() }, active)
            Files.writeString(file, "foreign")
            assertFailsWith<DesktopStartupBlockedException> { gate.run { fail("foreign data admitted") } }
            assertEquals("foreign", Files.readString(file))
            assertTrue(DesktopIndexCommitJournal(root).hasPending())
            println("rollback and foreign protection OK root=$length")
        }
    }
}
