package com.example.chatbar.data.repository

import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.WorldBook
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.IOException

class WorldBookRepository(private val storage: JsonFileStorage) {

    companion object {
        private const val ENTITY_TYPE = "world_books"
    }

    private val _worldBooks = MutableStateFlow<List<WorldBook>>(emptyList())
    val worldBooks: Flow<List<WorldBook>> = _worldBooks.asStateFlow()

    private var initialized = false

    suspend fun initialize() {
        if (initialized) return
        refreshCache()
        initialized = true
    }

    private suspend fun refreshCache() {
        _worldBooks.value = storage.loadAll(ENTITY_TYPE, WorldBook.serializer())
            .sortedBy { it.name }
    }

    suspend fun getAll(): List<WorldBook> {
        initialize()
        return _worldBooks.value
    }

    suspend fun getById(id: String, requireReadable: Boolean = false): WorldBook? {
        return storage.loadEntity(ENTITY_TYPE, id, WorldBook.serializer(), requireReadable)
    }

    suspend fun save(book: WorldBook) {
        storage.saveEntityPreservingRepresentation(ENTITY_TYPE, book.id,
            book.copy(updatedAt = System.currentTimeMillis()), WorldBook.serializer()) { it.id }
        refreshCache()
    }

    internal suspend fun getForEdit(id: String) = storage.loadEntityForEdit(
        ENTITY_TYPE, id, WorldBook.serializer()) { it.id }

    internal suspend fun saveWithItemOrigins(book: WorldBook, origins: com.example.chatbar.data.local.EntityItemOrigins) {
        storage.saveEntityPreservingRepresentation(ENTITY_TYPE, book.id,
            book.copy(updatedAt = System.currentTimeMillis()), WorldBook.serializer(), origins) { it.id }
        refreshCache()
    }

    /** Explicit replacement/recovery is separate from editing an existing representation. */
    suspend fun replace(book: WorldBook) {
        storage.saveEntity(ENTITY_TYPE, book.id, book.copy(updatedAt = System.currentTimeMillis()), WorldBook.serializer())
        refreshCache()
    }

    internal suspend fun refreshAfterRepresentationWrite() { refreshCache() }

    /** Copy the freshly read representation, rather than serializing a cached
     * DTO into a new file. Entry correspondence is explicit and order-preserving;
     * import replacement and ordinary edits keep their separate write intents. */
    internal suspend fun copyRepresentationFrom(
        sourceId: String, create: (WorldBook) -> WorldBook
    ): WorldBook = try {
        storage.withEntityRepresentations(setOf(ENTITY_TYPE)) {
            val source = read(ENTITY_TYPE, sourceId, WorldBook.serializer())
                ?: throw IOException("原世界书已不存在，未创建副本")
            if (source.id != sourceId) throw IOException("原世界书身份与文件不符，未创建副本")
            val planned = create(source)
            require(planned.id.isNotBlank() && planned.id != sourceId)
            require(planned.entries.size == source.entries.size)
            val remap = mapOf("/entries" to source.entries.zip(planned.entries) { before, after -> before.id to after.id })
            publish(ENTITY_TYPE, planned.id, planned, WorldBook.serializer(), file(ENTITY_TYPE, sourceId), source,
                remappedItemIds = remap, requireMissing = true, preserveAllUnowned = true)
            planned
        }
    } finally {
        // If cancellation arrives after the atomic publication, the valid new
        // file remains visible; never delete a committed copy to hide a failure.
        withContext(NonCancellable) { refreshCache() }
    }

    suspend fun delete(id: String) {
        storage.deleteEntity<WorldBook>(ENTITY_TYPE, id)
        refreshCache()
    }
}
