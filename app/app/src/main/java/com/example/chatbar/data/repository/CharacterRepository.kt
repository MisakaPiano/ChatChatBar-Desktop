package com.example.chatbar.data.repository

import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.CharacterCard
import com.example.chatbar.domain.card.CharacterSpeakerNamePolicy
import com.example.chatbar.domain.card.CharacterSpeakerRawRepresentation
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow

/**
 * 角色卡片仓库
 */
class CharacterRepository(private val storage: JsonFileStorage) {

    companion object {
        private const val ENTITY_TYPE = "character_cards"
    }

    private val projection = PublishedEntityCache<CharacterCard>(compareByDescending { it.updatedAt }) { it.id }
    val characters: Flow<List<CharacterCard>> = projection.values
    internal val cachedCharacters: List<CharacterCard> get() = projection.current

    private var initialized = false

    /** 初始化 - 从磁盘加载全部角色卡 */
    suspend fun initialize() {
        if (initialized) return
        refreshCache()
        initialized = true
    }

    private suspend fun refreshCache() {
        // A warm projection is a complete last-good snapshot. A failed read
        // cannot be published as confirmed deletion of an existing record.
        projection.reload { requireComplete -> storage.loadAll(ENTITY_TYPE, CharacterCard.serializer(), requireComplete = requireComplete) }
    }

    suspend fun getAll(): List<CharacterCard> {
        initialize()
        return projection.current
    }

    /** Migration input must be complete, even after an ordinary tolerant list
     * initialized this repository. Failed reads keep the last-good projection;
     * the next migration attempt must read the failed row again. */
    internal suspend fun getAllForSpeakerMigration(): List<CharacterCard> {
        projection.reload {
            storage.loadAll(ENTITY_TYPE, CharacterCard.serializer(), requireComplete = true)
        }
        initialized = true
        return projection.current
    }

    suspend fun getById(id: String, requireReadable: Boolean = false): CharacterCard? {
        return storage.loadEntity(ENTITY_TYPE, id, CharacterCard.serializer(), requireReadable)
    }

    suspend fun save(card: CharacterCard) {
        storage.saveEntityPreservingRepresentation(ENTITY_TYPE, card.id, card, CharacterCard.serializer(), onPublished = projection::published) { it.id }
        refreshCache()
    }

    /** Startup owns names only; never serialize an entire old card to normalize them. */
    internal suspend fun normalizeSpeakerNamesForMigration(expected: CharacterCard): Boolean {
        val normalized = CharacterSpeakerNamePolicy.normalizeUnique(expected.characters)
        if (normalized == expected.characters) return false
        val planned = expected.copy(characters = normalized)
        val caller = currentCoroutineContext()
        return withContext(NonCancellable) {
            val changed = storage.rewriteEntityIfUnchanged(ENTITY_TYPE, expected.id, expected, planned,
                CharacterCard.serializer(), checkAdmission = { caller.ensureActive() },
                onObserved = projection::published, onRemoved = { projection.removed(expected.id) }) { input, output ->
                CharacterSpeakerRawRepresentation.copy(input, output, expected, planned)
            }
            refreshCache()
            changed
        }
    }

    internal suspend fun getForEdit(id: String) = storage.loadEntityForEdit(
        ENTITY_TYPE, id, CharacterCard.serializer()) { it.id }

    internal suspend fun getForImport(id: String) = storage.loadEntityForEdit(
        ENTITY_TYPE, id, CharacterCard.serializer(), arrayWitnesses = setOf("characters")) { it.id }

    internal suspend fun saveWithItemOrigins(card: CharacterCard, origins: com.example.chatbar.data.local.EntityItemOrigins) {
        storage.saveEntityPreservingRepresentation(ENTITY_TYPE, card.id, card, CharacterCard.serializer(), origins, projection::published) { it.id }
        refreshCache()
    }

    /** An explicit imported replacement must not inherit the previous object's opaque fields. */
    suspend fun replace(card: CharacterCard) {
        storage.saveEntityWithPublication(ENTITY_TYPE, card.id, card, CharacterCard.serializer(), projection::published)
        refreshCache()
    }

    suspend fun update(card: CharacterCard) {
        val updated = card.copy(updatedAt = System.currentTimeMillis())
        save(updated)
    }

    internal fun representationPublished(value: CharacterCard) { projection.published(value) }

    internal suspend fun refreshAfterRepresentationWrite() { refreshCache() }

    suspend fun delete(id: String) {
        storage.deleteEntityWithPublication<CharacterCard>(ENTITY_TYPE, id, onRemoved = { projection.removed(id) })
    }

    internal suspend fun deleteWhen(id: String, matches: (CharacterCard) -> Boolean): Boolean {
        if (!storage.deleteEntityWhen(ENTITY_TYPE, id, CharacterCard.serializer(), matches,
                onRemoved = { projection.removed(id) })) return false
        return true
    }

    suspend fun exists(id: String): Boolean {
        return storage.exists(ENTITY_TYPE, id)
    }

    /** 搜索角色卡（名称模糊匹配） */
    suspend fun search(query: String): List<CharacterCard> {
        return getAll().filter { card ->
            card.name.contains(query, ignoreCase = true) ||
                card.characters.any { it.name.contains(query, ignoreCase = true) }
        }
    }
}
