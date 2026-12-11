package com.example.chatbar.domain.card

import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.CharacterCard
import com.example.chatbar.data.local.entity.WorldBook
import com.example.chatbar.data.repository.CharacterRepository
import com.example.chatbar.data.repository.WorldBookRepository
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.serialization.Serializable

class WorldBookMigration(
    private val storage: JsonFileStorage,
    private val characterRepository: CharacterRepository,
    private val worldBookRepository: WorldBookRepository
) {
    suspend fun run() {
        // A migration cannot treat a tolerant cold list as a complete input.
        val cardIds = characterRepository.getAllForWorldBookMigration().map { it.id }
        worldBookRepository.initialize()
        var migrated = 0
        for (cardId in cardIds) {
            val changed = storage.withEntityRepresentations(setOf(CARDS, BOOKS)) {
                val card = read(CARDS, cardId, CharacterCard.serializer()) ?: return@withEntityRepresentations false
                if (card.id != cardId) throw IOException("角色卡身份与原文件不符，未修改原件")
                val ids = card.worldBookIds.toMutableList()
                card.boundWorldBookId?.takeIf { it.isNotBlank() }?.let { ids += it }
                card.characterBook?.let { embedded ->
                    val raw = captureField(CARDS, cardId, "characterBook", CharacterCard.serializer())
                    val inheritsParent = embedded.sourcePresetKey.isNullOrBlank() && card.sourcePresetKey != null
                    val planned = embedded.copy(
                        name = embedded.name.ifBlank { "${card.name} 世界书" },
                        sourcePresetKey = if (inheritsParent) card.sourcePresetKey else embedded.sourcePresetKey,
                        sourcePresetVersion = if (inheritsParent) card.sourcePresetVersion else embedded.sourcePresetVersion
                    )
                    val id = persistEmbedded(this, raw, embedded, planned, cardId,
                        preserveSource = !embedded.sourcePresetKey.isNullOrBlank())
                    if (id != embedded.id) ids.replaceAll { if (it == embedded.id) id else it }
                    ids += id
                }
                val normalized = ids.filter { it.isNotBlank() }.distinct()
                if (normalized == card.worldBookIds && card.characterBook == null && card.boundWorldBookId == null) {
                    return@withEntityRepresentations false
                }
                val planned = card.copy(worldBookIds = normalized, characterBook = null,
                    boundWorldBookId = null, updatedAt = System.currentTimeMillis())
                publish(CARDS, cardId, planned, CharacterCard.serializer(), file(CARDS, cardId), card,
                    onPublished = characterRepository::representationPublished)
                true
            }
            if (changed) migrated++
        }
        // Each successful file publication already updated its own projection,
        // including partial progress followed by failure or cancellation. A failed
        // read must never trigger a lossy best-effort reload in a finally block.
        characterRepository.refreshAfterRepresentationWrite()
        worldBookRepository.refreshAfterRepresentationWrite()
        storage.saveSingleton(STATE_TYPE,
            WorldBookMigrationState(System.currentTimeMillis(), migrated), WorldBookMigrationState.serializer())
    }

    private fun persistEmbedded(
        scope: JsonFileStorage.LockedEntityRepresentations, raw: File,
        original: WorldBook, book: WorldBook, cardId: String, preserveSource: Boolean
    ): String = with(scope) {
        val sourceFingerprint = fingerprint(raw, WorldBook.serializer())
        val ownedPaths = buildSet {
            add("/id"); add("/createdAt"); add("/updatedAt")
            original.entries.indices.forEach { add("/entries/$it/id") }
            if (original.name.isBlank()) add("/name")
            if (!preserveSource) { add("/sourcePresetKey"); add("/sourcePresetVersion") }
        }
        val sourceScalars = retainedScalars(raw, WorldBook.serializer(), ownedPaths)
            ?: throw IOException("内嵌世界书声明字段重复，无法证明迁移表示；原件已保留")
        fun canReuse(id: String, candidate: WorldBook): Boolean? {
            val existing = read(BOOKS, id, WorldBook.serializer()) ?: return null
            if (existing.id != id) throw IOException("独立世界书身份与原文件不符，未修改原件")
            if (!existing.sameLegacyContent(candidate, preserveSource)) return false
            val existingFile = file(BOOKS, id)
            if (fingerprint(existingFile, WorldBook.serializer()) != sourceFingerprint) return false
            val existingScalars = retainedScalars(existingFile, WorldBook.serializer(), ownedPaths) ?: return false
            // Extra declared default fields in the target do not consume a
            // source token; every non-owned token actually present in the
            // source must, however, survive at the same declared item path.
            return sourceScalars.all { (path, tokens) -> existingScalars[path] == tokens }
        }
        fun create(candidate: WorldBook) {
            val remap = if (candidate.entries.map { it.id } == original.entries.map { it.id }) emptyMap()
                else mapOf("/entries" to original.entries.zip(candidate.entries) { old, next -> old.id to next.id })
            publish(BOOKS, candidate.id, candidate, WorldBook.serializer(), raw, original,
                remappedItemIds = remap, requireMissing = true, preserveAllUnowned = true,
                onPublished = worldBookRepository::representationPublished)
        }
        if (book.id.isNotBlank()) {
            when (canReuse(book.id, book)) {
                null -> { create(book); return@with book.id }
                true -> return@with book.id
                false -> Unit
            }
        }
        var attempt = 0
        while (true) {
            val id = migrationId("book", cardId, book.id, attempt.toString())
            val copy = book.copy(id = id, entries = book.entries.mapIndexed { index, entry ->
                entry.copy(id = migrationId("entry", id, entry.id, index.toString()))
            })
            when (canReuse(id, copy)) {
                null -> { create(copy); return@with id }
                true -> return@with id
                false -> attempt++
            }
        }
        @Suppress("UNREACHABLE_CODE") error("unreachable")
    }

    private fun WorldBook.sameLegacyContent(other: WorldBook, preserveSource: Boolean): Boolean =
        (!preserveSource || (sourcePresetKey == other.sourcePresetKey && sourcePresetVersion == other.sourcePresetVersion)) &&
        copy(sourcePresetKey = null, sourcePresetVersion = null, createdAt = 0, updatedAt = 0) ==
            other.copy(sourcePresetKey = null, sourcePresetVersion = null, createdAt = 0, updatedAt = 0)

    private companion object {
        const val CARDS = "character_cards"
        const val BOOKS = "world_books"
        const val STATE_TYPE = "world_book_migration_state"
        fun migrationId(vararg parts: String): String = UUID.nameUUIDFromBytes(
            parts.joinToString(prefix = "chatbar-world-book-migration:", separator = "") { "${it.length}:$it" }
                .toByteArray(Charsets.UTF_8)).toString()
    }
}

@Serializable
private data class WorldBookMigrationState(val lastRunAt: Long, val migratedCharacters: Int)
