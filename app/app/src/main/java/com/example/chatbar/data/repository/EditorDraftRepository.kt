package com.example.chatbar.data.repository

import com.example.chatbar.data.local.PreservedEntityJson
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.EntityPayloadWitness
import com.example.chatbar.data.local.EntityEditRecord
import com.example.chatbar.data.local.EntityEditSource
import com.example.chatbar.data.local.EntityItemOrigins
import com.example.chatbar.data.local.characterCardEditPayload
import com.example.chatbar.data.local.worldBookEditPayload
import java.io.IOException
import com.example.chatbar.data.local.entity.CharacterCard
import com.example.chatbar.data.local.entity.EditorDraft
import com.example.chatbar.data.local.entity.EditorDraftMode
import com.example.chatbar.data.local.entity.EditorDraftType
import com.example.chatbar.data.local.entity.FormatCard
import com.example.chatbar.data.local.entity.WorldBook
import com.example.chatbar.domain.backup.LocalDataMaintenance
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest

class EditorDraftRepository(
    private val storage: JsonFileStorage,
    private val json: Json = storage.json
) {
    companion object {
        private const val ENTITY_TYPE = "edit_drafts"
        private const val EMPTY_UNOWNED = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

        fun draftId(type: EditorDraftType, targetId: String?): String {
            val suffix = targetId?.takeIf { it.isNotBlank() } ?: "new"
            return "${type.name.lowercase()}_$suffix"
        }
    }

    private val projection = PublishedEntityCache<EditorDraft>(compareByDescending { it.updatedAt }) { it.id }
    val drafts: Flow<List<EditorDraft>> = projection.values
    val refreshWarning: Flow<String?> = projection.refreshWarning
    private val mutationMutex = Mutex()

    private var initialized = false

    suspend fun initialize() {
        if (initialized) return
        refreshCache()
        initialized = true
    }

    private suspend fun refreshCache() {
        projection.reload { complete -> storage.loadAll(ENTITY_TYPE, EditorDraft.serializer(), requireComplete = complete) }
    }

    private suspend fun refreshAfterCommit() {
        projection.reloadAfterCommit("草稿变更已保存，但列表刷新失败") { complete ->
            storage.loadAll(ENTITY_TYPE, EditorDraft.serializer(), requireComplete = complete)
        }
    }

    suspend fun getAll(): List<EditorDraft> {
        initialize()
        return projection.current
    }

    suspend fun getById(id: String): EditorDraft? {
        initialize()
        return storage.loadEntity(ENTITY_TYPE, id, EditorDraft.serializer())
    }

    suspend fun getForTarget(type: EditorDraftType, targetId: String?): EditorDraft? =
        getById(draftId(type, targetId))

    suspend fun getLatestNew(type: EditorDraftType): EditorDraft? =
        getAll().firstOrNull { it.entityType == type && it.isNew }

    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    internal suspend fun getForEdit(id: String): EntityEditRecord<EditorDraft>? {
        initialize()
        val record = storage.loadEntityForEdit(ENTITY_TYPE, id, EditorDraft.serializer()) { it.id } ?: return null
        if (record.value.entityType != EditorDraftType.CHARACTER_CARD || record.value.characterPayload == null) return record
        // Revalidate this exact wrapper under its lock; no mixed DTO/raw versions.
        return storage.withEntityRepresentations(setOf(ENTITY_TYPE)) {
            val (raw, _) = characterCardEditPayload(record.source.copy(payloadField = "characterPayload"), json)
            record.copy(itemWitnesses = mapOf("characters" to PreservedEntityJson.unownedArrayItemFingerprints(
                raw, "characters", CharacterCard.serializer().descriptor, json)),
                payloadWitnesses = mapOf("characterPayload" to EntityPayloadWitness(
                    fingerprint(raw, CharacterCard.serializer()),
                    fingerprint(sourceFile(record.source), EditorDraft.serializer(), setOf("/characterPayload")))))
        }
    }

    internal suspend fun getForTargetForEdit(type: EditorDraftType, targetId: String?) =
        getForEdit(draftId(type, targetId))

    internal suspend fun getLatestNewForEdit(type: EditorDraftType): EntityEditRecord<EditorDraft>? =
        getAll().firstOrNull { it.entityType == type && it.isNew }?.let { getForEdit(it.id) }

    /** Freeze before any lock wait; compare both the DTO and actual raw version. */
    internal suspend fun saveWorldBookRepresentation(
        draft: EditorDraft, expected: EditorDraft?, expectedSource: EntityEditSource?,
        itemOrigins: EntityItemOrigins?, checkCommitAllowed: () -> Unit = {}
    ): EntityEditRecord<EditorDraft>? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val captured = json.decodeFromString(EditorDraft.serializer(), json.encodeToString(EditorDraft.serializer(), draft))
        val prior = expected?.let { json.decodeFromString(EditorDraft.serializer(), json.encodeToString(EditorDraft.serializer(), it)) }
        val origins = itemOrigins?.snapshot()
        require(captured.entityType == EditorDraftType.WORLD_BOOK && captured.worldBookPayload != null)
        mutationMutex.withLock {
            val types = setOfNotNull(ENTITY_TYPE, origins?.source?.entityType)
            storage.withEntityRepresentations(types) {
                checkCommitAllowed()
                val destination = draftId(captured.entityType, captured.targetId)
                val expectedId = prior?.id ?: destination
                val existing = read(ENTITY_TYPE, expectedId, EditorDraft.serializer())
                if (existing != prior) return@withEntityRepresentations null
                if (prior != null) {
                    val proof = requireNotNull(expectedSource) { "原草稿缺少精确版本，未覆盖" }
                    require(proof.entityType == ENTITY_TYPE && proof.id == expectedId && proof.payloadField == null)
                    sourceFile(proof)
                }
                if (destination != expectedId && read(ENTITY_TYPE, destination, EditorDraft.serializer()) != null)
                    return@withEntityRepresentations null
                val normalized = captured.copy(id = destination, updatedAt = System.currentTimeMillis())
                if (origins == null) {
                    require(prior == null) { "已有草稿没有原文来源，未覆盖" }
                    publishNew(ENTITY_TYPE, destination, normalized, EditorDraft.serializer(), projection::published, checkCommitAllowed)
                } else {
                    val (sourceRaw, beforePayload) = worldBookEditPayload(origins.source, json, boundTargetId = normalized.targetId)
                    val rendered = renderEditedRepresentation(sourceRaw, beforePayload,
                        checkNotNull(normalized.worldBookPayload), WorldBook.serializer(), origins)
                    publishWithRawFields(ENTITY_TYPE, destination, normalized, EditorDraft.serializer(),
                        prior?.let { file(ENTITY_TYPE, it.id) }, prior,
                        normalized.copy(worldBookPayload = prior?.worldBookPayload ?: normalized.worldBookPayload),
                        mapOf("worldBookPayload" to rendered), projection::published,
                        fieldSources = mapOf("worldBookPayload" to origins.source), containerSource = expectedSource,
                        checkCommitAllowed = checkCommitAllowed, requireMissing = destination != expectedId)
                }
            }
        }
    }

    /** Freeze before any lock wait; compare both the DTO and actual raw version. */
    internal suspend fun saveCharacterRepresentation(
        draft: EditorDraft, expected: EditorDraft?, expectedSource: EntityEditSource?,
        itemOrigins: EntityItemOrigins?, checkCommitAllowed: () -> Unit = {}
    ): EntityEditRecord<EditorDraft>? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val captured = json.decodeFromString(EditorDraft.serializer(), json.encodeToString(EditorDraft.serializer(), draft))
        val prior = expected?.let { json.decodeFromString(EditorDraft.serializer(), json.encodeToString(EditorDraft.serializer(), it)) }
        val origins = itemOrigins?.snapshot()
        require(captured.entityType == EditorDraftType.CHARACTER_CARD && captured.characterPayload != null)
        mutationMutex.withLock {
            val types = setOfNotNull(ENTITY_TYPE, origins?.source?.entityType)
            storage.withEntityRepresentations(types) {
                checkCommitAllowed()
                val destination = draftId(captured.entityType, captured.targetId)
                val expectedId = prior?.id ?: destination
                val existing = read(ENTITY_TYPE, expectedId, EditorDraft.serializer())
                if (existing != prior) return@withEntityRepresentations null
                if (prior != null) {
                    val proof = requireNotNull(expectedSource) { "原草稿缺少精确版本，未覆盖" }
                    require(proof.entityType == ENTITY_TYPE && proof.id == expectedId && proof.payloadField == null)
                    sourceFile(proof)
                }
                if (destination != expectedId && read(ENTITY_TYPE, destination, EditorDraft.serializer()) != null)
                    return@withEntityRepresentations null
                val normalized = captured.copy(id = destination, updatedAt = System.currentTimeMillis())
                if (origins == null) {
                    require(prior == null) { "已有草稿没有原文来源，未覆盖" }
                    publishNew(ENTITY_TYPE, destination, normalized, EditorDraft.serializer(), projection::published, checkCommitAllowed)
                        .copy(payloadWitnesses = mapOf("characterPayload" to EntityPayloadWitness(EMPTY_UNOWNED, EMPTY_UNOWNED)))
                } else {
                    val (sourceRaw, beforePayload) = characterCardEditPayload(origins.source, json, boundTargetId = normalized.targetId)
                    val rendered = renderEditedRepresentation(sourceRaw, beforePayload,
                        checkNotNull(normalized.characterPayload), CharacterCard.serializer(), origins)
                    val witness = EntityPayloadWitness(fingerprint(rendered, CharacterCard.serializer()),
                        prior?.let { fingerprint(file(ENTITY_TYPE, it.id), EditorDraft.serializer(), setOf("/characterPayload")) } ?: EMPTY_UNOWNED)
                    publishWithRawFields(ENTITY_TYPE, destination, normalized, EditorDraft.serializer(),
                        prior?.let { file(ENTITY_TYPE, it.id) }, prior,
                        normalized.copy(characterPayload = prior?.characterPayload ?: normalized.characterPayload),
                        mapOf("characterPayload" to rendered), projection::published,
                        fieldSources = mapOf("characterPayload" to origins.source), containerSource = expectedSource,
                        checkCommitAllowed = checkCommitAllowed, requireMissing = destination != expectedId).copy(payloadWitnesses = mapOf("characterPayload" to witness))
                }
            }
        }
    }

    internal suspend fun deleteRepresentationIfUnchanged(draft: EditorDraft, source: EntityEditSource): Boolean =
        mutationMutex.withLock {
            storage.withEntityRepresentations(setOf(ENTITY_TYPE)) {
                if (read(ENTITY_TYPE, draft.id, EditorDraft.serializer()) != draft) return@withEntityRepresentations false
                require(source.entityType == ENTITY_TYPE && source.id == draft.id && source.payloadField == null)
                try { sourceFile(source) } catch (error: IOException) { return@withEntityRepresentations false }
                deletePublished<EditorDraft>(ENTITY_TYPE, draft.id, projection::removed)
            }
        }

    suspend fun hasDraft(type: EditorDraftType, targetId: String): Boolean =
        getForTarget(type, targetId) != null

    suspend fun save(draft: EditorDraft): EditorDraft = mutationMutex.withLock {
        write(draft)
    }

    /** A null expected snapshot requires the destination draft to be absent. */
    suspend fun saveIfUnchanged(draft: EditorDraft, expected: EditorDraft?): EditorDraft? = mutationMutex.withLock {
        LocalDataMaintenance.access {
            val destination = draftId(draft.entityType, draft.targetId)
            val expectedId = expected?.id ?: destination
            if (readStrict(expectedId) != expected) return@access null
            if (destination != expectedId && readStrict(destination) != null) return@access null
            write(draft)
        }
    }

    private suspend fun write(draft: EditorDraft): EditorDraft {
        val now = System.currentTimeMillis()
        val normalized = draft.copy(id = draftId(draft.entityType, draft.targetId), updatedAt = now)
        storage.saveEntityWithPublication(ENTITY_TYPE, normalized.id, normalized, EditorDraft.serializer(), projection::published)
        refreshAfterCommit()
        return normalized
    }

    suspend fun delete(id: String, requireSuccess: Boolean = false) = mutationMutex.withLock {
        storage.deleteEntityWithPublication<EditorDraft>(ENTITY_TYPE, id, requireSuccess, onRemoved = { projection.removed(id) })
        refreshAfterCommit()
    }

    suspend fun deleteIfUnchanged(draft: EditorDraft): Boolean = mutationMutex.withLock {
        LocalDataMaintenance.access {
            if (readStrict(draft.id) != draft) return@access false
            storage.deleteEntityWithPublication<EditorDraft>(ENTITY_TYPE, draft.id, requireSuccess = true, onRemoved = { projection.removed(draft.id) })
            refreshAfterCommit()
            true
        }
    }

    private suspend fun readStrict(id: String): EditorDraft? =
        storage.loadEntity(ENTITY_TYPE, id, EditorDraft.serializer(), requireReadable = true)

    suspend fun <T> withDraftsForAssetCleanup(cleanup: suspend (List<EditorDraft>) -> T): T = mutationMutex.withLock {
        LocalDataMaintenance.access {
            cleanup(storage.loadAll(ENTITY_TYPE, EditorDraft.serializer(), requireComplete = true))
        }
    }

    suspend fun deleteForTarget(type: EditorDraftType, targetId: String?) {
        delete(draftId(type, targetId))
    }

    fun characterDraft(
        targetId: String?,
        draftSessionId: String,
        payload: CharacterCard,
        base: CharacterCard?,
        draftAssetPaths: List<String>,
        pendingDeletedAssets: List<String>,
        pendingDeletedDocumentIds: List<String>,
        openModalState: String? = null
    ): EditorDraft = EditorDraft(
        id = draftId(EditorDraftType.CHARACTER_CARD, targetId),
        entityType = EditorDraftType.CHARACTER_CARD,
        mode = if (targetId == null) EditorDraftMode.CREATE else EditorDraftMode.EDIT,
        targetId = targetId,
        draftSessionId = draftSessionId,
        baseUpdatedAt = base?.updatedAt,
        baseHash = base?.let(::characterHash),
        characterPayload = payload,
        draftAssetPaths = draftAssetPaths.distinct(),
        pendingDeletedAssets = pendingDeletedAssets.distinct(),
        pendingDeletedDocumentIds = pendingDeletedDocumentIds.distinct(),
        openModalState = openModalState
    )

    fun formatDraft(
        targetId: String?,
        draftSessionId: String,
        payload: FormatCard,
        base: FormatCard?,
        openModalState: String? = null
    ): EditorDraft = EditorDraft(
        id = draftId(EditorDraftType.FORMAT_CARD, targetId),
        entityType = EditorDraftType.FORMAT_CARD,
        mode = if (targetId == null) EditorDraftMode.CREATE else EditorDraftMode.EDIT,
        targetId = targetId,
        draftSessionId = draftSessionId,
        baseUpdatedAt = base?.createdAt,
        baseHash = base?.let { hash(it, FormatCard.serializer()) },
        formatPayload = payload,
        openModalState = openModalState
    )

    fun worldBookDraft(
        targetId: String?,
        draftSessionId: String,
        payload: WorldBook,
        base: WorldBook?,
        openModalState: String? = null,
        baseUnownedHash: String? = null
    ): EditorDraft = EditorDraft(
        id = draftId(EditorDraftType.WORLD_BOOK, targetId),
        entityType = EditorDraftType.WORLD_BOOK,
        mode = if (targetId == null) EditorDraftMode.CREATE else EditorDraftMode.EDIT,
        targetId = targetId,
        draftSessionId = draftSessionId,
        baseUpdatedAt = base?.updatedAt,
        baseHash = base?.let { hash(it, WorldBook.serializer()) },
        worldBookPayload = payload,
        openModalState = openModalState,
        worldBookBaseUnownedHash = baseUnownedHash
    )

    fun isChanged(base: CharacterCard?, draft: EditorDraft): Boolean =
        base != null && draft.baseHash != null && characterHash(base) != draft.baseHash

    fun sameCharacterContent(left: CharacterCard, right: CharacterCard): Boolean =
        characterHash(left) == characterHash(right)

    fun isChanged(base: FormatCard?, draft: EditorDraft): Boolean =
        base != null && draft.baseHash != null && hash(base, FormatCard.serializer()) != draft.baseHash

    fun isChanged(base: WorldBook?, draft: EditorDraft): Boolean =
        base != null && draft.baseHash != null && hash(base, WorldBook.serializer()) != draft.baseHash

    private fun characterHash(card: CharacterCard): String = hash(
        card.copy(
            ragIndexStatus = "",
            ragIndexDone = 0,
            ragIndexTotal = 0,
            ragIndexMessage = null,
            ragIndexedAt = null,
            customDocuments = card.customDocuments.map {
                it.copy(
                    contentHash = null,
                    indexedHash = null,
                    ragStatus = "",
                    ragChunkCount = 0,
                    ragIndexedAt = null,
                    ragError = null
                )
            },
            pendingSpeakerRenameTasks = emptyList(),
            updatedAt = 0L
        ),
        CharacterCard.serializer()
    )

    private fun <T> hash(value: T, serializer: KSerializer<T>): String {
        val bytes = json.encodeToString(serializer, value).toByteArray(Charsets.UTF_8)
        return MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
    }
}
