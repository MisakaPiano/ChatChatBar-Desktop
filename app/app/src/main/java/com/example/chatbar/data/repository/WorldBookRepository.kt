package com.example.chatbar.data.repository

import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.WorldBook
import kotlinx.coroutines.flow.Flow
import java.io.IOException

class WorldBookRepository(private val storage: JsonFileStorage) {

    companion object {
        private const val ENTITY_TYPE = "world_books"
    }

    private val projection = PublishedEntityCache<WorldBook>(compareBy { it.name }) { it.id }
    val worldBooks: Flow<List<WorldBook>> = projection.values

    private var initialized = false

    suspend fun initialize() {
        if (initialized) return
        refreshCache()
        initialized = true
    }

    private suspend fun refreshCache() {
        // A warm projection is a complete last-good snapshot. A failed read
        // cannot be published as confirmed deletion of an existing record.
        projection.reload { requireComplete -> storage.loadAll(ENTITY_TYPE, WorldBook.serializer(), requireComplete = requireComplete) }
    }

    suspend fun getAll(): List<WorldBook> {
        initialize()
        return projection.current
    }

    suspend fun getById(id: String, requireReadable: Boolean = false): WorldBook? {
        return storage.loadEntity(ENTITY_TYPE, id, WorldBook.serializer(), requireReadable)
    }

    suspend fun save(book: WorldBook) {
        storage.saveEntityPreservingRepresentation(ENTITY_TYPE, book.id,
            book.copy(updatedAt = System.currentTimeMillis()), WorldBook.serializer(), onPublished = projection::published) { it.id }
        refreshCache()
    }

    internal suspend fun getForEdit(id: String) = storage.loadEntityForEdit(
        ENTITY_TYPE, id, WorldBook.serializer()) { it.id }

    internal suspend fun saveWithItemOrigins(book: WorldBook, origins: com.example.chatbar.data.local.EntityItemOrigins) =
        saveForEditor(book, origins)

    /** The source receipt is computed from the staged bytes under the write lock.
     * A tracked editor must not adopt some later writer's file as its own save. */
    internal suspend fun saveForEditor(book: WorldBook,
        origins: com.example.chatbar.data.local.EntityItemOrigins? = null,
        checkCommitAllowed: () -> Unit = {}
    ): com.example.chatbar.data.local.EntityEditRecord<WorldBook> {
        val saved = storage.saveEntityPreservingRepresentation(ENTITY_TYPE, book.id,
            book.copy(updatedAt = System.currentTimeMillis()), WorldBook.serializer(), origins, projection::published,
            checkCommitAllowed = checkCommitAllowed) { it.id }
        // All regular repository mutations synchronously maintain this projection.
        // First use still loads the rest of the collection; a warm tracked save
        // returns its exact commit receipt without a second full-library read.
        if (!initialized) initialize()
        return saved
    }

    /** Explicit replacement/recovery is separate from editing an existing representation. */
    suspend fun replace(book: WorldBook) {
        storage.saveEntityWithPublication(ENTITY_TYPE, book.id, book.copy(updatedAt = System.currentTimeMillis()), WorldBook.serializer(), projection::published)
        refreshCache()
    }

    internal fun representationPublished(value: WorldBook) { projection.published(value) }

    internal suspend fun refreshAfterRepresentationWrite() { refreshCache() }

    /** Copy the freshly read representation, rather than serializing a cached
     * DTO into a new file. Entry correspondence is explicit and order-preserving;
     * import replacement and ordinary edits keep their separate write intents. */
    internal suspend fun copyRepresentationFrom(
        sourceId: String, create: (WorldBook) -> WorldBook
    ): WorldBook {
        val result =
        storage.withEntityRepresentations(setOf(ENTITY_TYPE)) {
            val source = read(ENTITY_TYPE, sourceId, WorldBook.serializer())
                ?: throw IOException("原世界书已不存在，未创建副本")
            if (source.id != sourceId) throw IOException("原世界书身份与文件不符，未创建副本")
            val planned = create(source)
            require(planned.id.isNotBlank() && planned.id != sourceId)
            require(planned.entries.size == source.entries.size)
            val remap = mapOf("/entries" to source.entries.zip(planned.entries) { before, after -> before.id to after.id })
            publish(ENTITY_TYPE, planned.id, planned, WorldBook.serializer(), file(ENTITY_TYPE, sourceId), source,
                remappedItemIds = remap, requireMissing = true, preserveAllUnowned = true, onPublished = projection::published)
            planned
        }
        refreshCache()
        return result
    }

    suspend fun delete(id: String) {
        storage.deleteEntityWithPublication<WorldBook>(ENTITY_TYPE, id, onRemoved = { projection.removed(id) })
        refreshCache()
    }
}
