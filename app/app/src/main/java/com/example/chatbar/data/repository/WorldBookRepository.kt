package com.example.chatbar.data.repository

import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.EntityEditRecord
import com.example.chatbar.data.local.EntityEditSource
import com.example.chatbar.data.local.EntityItemOrigins
import com.example.chatbar.data.local.worldBookEditPayload
import com.example.chatbar.data.local.entity.WorldBook
import kotlinx.coroutines.flow.Flow
import java.io.IOException

internal open class WorldBookRepresentationConflictException(message: String) : IOException(message)
internal class WorldBookSourceVersionConflictException : WorldBookRepresentationConflictException("原世界书已变化，未覆盖；请保留为新副本")
internal class WorldBookUnknownDataConflictException : WorldBookRepresentationConflictException("原世界书的扩展数据已变化，未覆盖；请保留为新副本")

class WorldBookRepository(private val storage: JsonFileStorage) {

    companion object {
        private const val ENTITY_TYPE = "world_books"
    }

    private val projection = PublishedEntityCache<WorldBook>(compareBy { it.name }) { it.id }
    val worldBooks: Flow<List<WorldBook>> = projection.values
    val refreshWarning: Flow<String?> = projection.refreshWarning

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

    private suspend fun refreshAfterCommit() {
        projection.reloadAfterCommit("世界书变更已保存，但列表刷新失败") { requireComplete ->
            storage.loadAll(ENTITY_TYPE, WorldBook.serializer(), requireComplete = requireComplete)
        }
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
        refreshAfterCommit()
    }

    internal fun createEditSourceOwner() = storage.createWorldBookEditSourceOwner()

    internal suspend fun getForEdit(id: String,
        retainedSourceOwner: com.example.chatbar.data.local.RetainedEntitySource.Owner? = null
    ) = storage.loadEntityForEdit(
        ENTITY_TYPE, id, WorldBook.serializer(), captureUnownedFingerprint = true,
        retainedSourceOwner = retainedSourceOwner) { it.id }

    internal suspend fun saveWithItemOrigins(book: WorldBook, origins: com.example.chatbar.data.local.EntityItemOrigins) =
        saveForEditor(book, origins)

    /** The source receipt is computed from the staged bytes under the write lock.
     * A tracked editor must not adopt some later writer's file as its own save. */
    internal suspend fun saveForEditor(book: WorldBook,
        origins: com.example.chatbar.data.local.EntityItemOrigins? = null,
        retainedSourceOwner: com.example.chatbar.data.local.RetainedEntitySource.Owner? = null,
        checkCommitAllowed: () -> Unit = {}
    ): com.example.chatbar.data.local.EntityEditRecord<WorldBook> {
        // A retained-source receipt must have no fallible collection read after commit.
        if (retainedSourceOwner != null) initialize()
        val saved = storage.saveEntityPreservingRepresentation(ENTITY_TYPE, book.id,
            book.copy(updatedAt = System.currentTimeMillis()), WorldBook.serializer(), origins, projection::published,
            checkCommitAllowed = checkCommitAllowed, captureUnownedFingerprint = true,
            retainedSourceOwner = retainedSourceOwner) { it.id }
        // All regular repository mutations synchronously maintain this projection.
        // First use still loads the rest of the collection; a warm tracked save
        // returns its exact commit receipt without a second full-library read.
        if (!initialized) initialize()
        return saved
    }

    internal suspend fun saveFromEditorRepresentation(
        book: WorldBook, itemOrigins: EntityItemOrigins, expectedTarget: EntityEditSource?,
        baseUnownedHash: String?,
        retainedSourceOwner: com.example.chatbar.data.local.RetainedEntitySource.Owner? = null,
        checkCommitAllowed: () -> Unit
    ): EntityEditRecord<WorldBook> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val planned = storage.json.decodeFromString(WorldBook.serializer(), storage.json.encodeToString(WorldBook.serializer(), book))
        val origins = itemOrigins.snapshot()
        // Read collection metadata before publication so a later refresh error
        // cannot turn a successful commit into a missing source receipt.
        initialize()
        storage.withEntityRepresentations(setOf(ENTITY_TYPE, origins.source.entityType)) {
            checkCommitAllowed()
            val current = read(ENTITY_TYPE, planned.id, WorldBook.serializer())
            if (expectedTarget == null) {
                if (current != null) throw IOException("新副本目标已存在，未覆盖")
            } else {
                require(expectedTarget.entityType == ENTITY_TYPE && expectedTarget.id == planned.id && expectedTarget.payloadField == null)
                // A receipt may carry a recovery snapshot. Target CAS must
                // always inspect the live file, never that older retained copy.
                sourceFile(expectedTarget.copy(retained = null))
                if (current == null) throw IOException("原世界书已删除，请另存新副本")
            }
            if (current != null && origins.source.entityType == ENTITY_TYPE) {
                // A retained original permits recovery into a missing new ID,
                // never permission to overwrite a newer or unrelated live record.
                if (origins.source.id != planned.id ||
                    (origins.source.retained != null && expectedTarget?.rawSha256 != origins.source.rawSha256))
                    throw WorldBookSourceVersionConflictException()
            }
            val (raw, before) = try {
                worldBookEditPayload(origins.source, storage.json, boundTargetId = planned.id.takeIf { current != null })
            } catch (_: com.example.chatbar.data.local.WorldBookEditTargetMismatchException) {
                throw WorldBookSourceVersionConflictException()
            }
            if (current != null && origins.source.entityType == "edit_drafts") {
                val baseline = baseUnownedHash ?: fingerprint(raw, WorldBook.serializer())
                if (fingerprint(file(ENTITY_TYPE, planned.id), WorldBook.serializer()) != baseline)
                    throw WorldBookUnknownDataConflictException()
            }
            val rendered = renderEditedRepresentation(raw, before, planned, WorldBook.serializer(), origins)
            var receipt: EntityEditRecord<WorldBook>? = null
            publish(ENTITY_TYPE, planned.id, planned, WorldBook.serializer(), rendered, planned,
                requireMissing = expectedTarget == null, preserveAllUnowned = true,
                onPublished = projection::published, onPublishedEdit = { receipt = it },
                retainedSourceOwner = retainedSourceOwner, checkCommitAllowed = checkCommitAllowed)
            checkNotNull(receipt)
        }
    }

    /** Explicit replacement/recovery is separate from editing an existing representation. */
    suspend fun replace(book: WorldBook) {
        storage.saveEntityWithPublication(ENTITY_TYPE, book.id, book.copy(updatedAt = System.currentTimeMillis()), WorldBook.serializer(), projection::published)
        refreshAfterCommit()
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
        refreshAfterCommit()
        return result
    }

    suspend fun delete(id: String) {
        storage.deleteEntityWithPublication<WorldBook>(ENTITY_TYPE, id, requireSuccess = true, onRemoved = { projection.removed(id) })
        refreshAfterCommit()
    }
}
