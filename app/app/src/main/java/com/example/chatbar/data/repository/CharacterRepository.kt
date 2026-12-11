package com.example.chatbar.data.repository

import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.EntityEditRecord
import com.example.chatbar.data.local.EntityEditSource
import com.example.chatbar.data.local.EntityItemOrigins
import com.example.chatbar.data.local.RetainedEntitySource
import com.example.chatbar.data.local.characterCardEditPayload
import com.example.chatbar.data.local.entity.DocumentInfo
import java.io.IOException
import com.example.chatbar.data.local.entity.CharacterCard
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
    val refreshWarning: Flow<String?> = projection.refreshWarning
    internal val cachedCharacters: List<CharacterCard> get() = projection.current

    private var initialized = false

    /** 初始化 - 从磁盘加载全部角色卡 */
    suspend fun initialize() {
        if (initialized) return
        refreshCache()
        initialized = true
    }

    private suspend fun refreshCache() {
        projection.reload { requireComplete -> storage.loadAll(ENTITY_TYPE, CharacterCard.serializer(), requireComplete = requireComplete) }
    }

    private suspend fun refreshAfterCommit() {
        projection.reloadAfterCommit("角色卡变更已保存，但列表刷新失败") { requireComplete ->
            storage.loadAll(ENTITY_TYPE, CharacterCard.serializer(), requireComplete = requireComplete)
        }
    }

    suspend fun getAll(): List<CharacterCard> {
        initialize()
        return projection.current
    }

    /** Complete physical input, independent of earlier tolerant UI loading. */
    internal suspend fun getAllForWorldBookMigration(): List<CharacterCard> {
        projection.reload {
            storage.loadAll(ENTITY_TYPE, CharacterCard.serializer(), requireComplete = true)
        }
        initialized = true
        return projection.current
    }

    internal fun representationPublished(value: CharacterCard) { projection.published(value) }

    internal suspend fun refreshAfterRepresentationWrite() { refreshCache() }

    suspend fun getById(id: String, requireReadable: Boolean = false): CharacterCard? {
        return storage.loadEntity(ENTITY_TYPE, id, CharacterCard.serializer(), requireReadable)
    }

    suspend fun save(card: CharacterCard) {
        storage.saveEntityPreservingRepresentation(ENTITY_TYPE, card.id, card, CharacterCard.serializer(),
            onPublished = projection::published) { it.id }
        refreshAfterCommit()
    }

    /** Transfer overwrite is an explicit replacement, never an ordinary edit. */
    suspend fun replace(card: CharacterCard) {
        storage.saveEntityWithPublication(ENTITY_TYPE, card.id, card, CharacterCard.serializer(), projection::published)
        refreshAfterCommit()
    }

    internal fun createEditSourceOwner() = storage.createCharacterEditSourceOwner()

    internal suspend fun getForEdit(id: String, owner: RetainedEntitySource.Owner? = null) =
        storage.loadEntityForEdit(ENTITY_TYPE, id, CharacterCard.serializer(),
            arrayWitnesses = setOf("characters"), captureUnownedFingerprint = true, retainedSourceOwner = owner) { it.id }

    /** Carries the exact published representation back to the editor. A later
     * read of this identity must not be mistaken for this operation's receipt. */
    internal suspend fun saveFromEditorRepresentation(
        card: CharacterCard, itemOrigins: EntityItemOrigins?, expectedTarget: EntityEditSource?,
        baseUnownedHash: String?, owner: RetainedEntitySource.Owner,
        allowOwnedOverwrite: Boolean = false, checkCommitAllowed: () -> Unit
    ): EntityEditRecord<CharacterCard> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val planned = storage.json.decodeFromString(CharacterCard.serializer(), storage.json.encodeToString(CharacterCard.serializer(), card))
        val origins = itemOrigins?.snapshot()
        initialize()
        storage.withEntityRepresentations(setOfNotNull(ENTITY_TYPE, origins?.source?.entityType)) {
            checkCommitAllowed()
            val current = read(ENTITY_TYPE, planned.id, CharacterCard.serializer())
            if (expectedTarget == null) {
                if (current != null) throw IOException("新副本目标已存在，未覆盖")
            } else {
                require(expectedTarget.entityType == ENTITY_TYPE && expectedTarget.id == planned.id && expectedTarget.payloadField == null)
                sourceFile(expectedTarget.copy(retained = null))
                if (current == null) throw IOException("原角色卡已删除，请另存新副本")
            }
            if (origins == null) {
                require(current == null) { "已有角色卡缺少原文来源，未覆盖" }
                return@withEntityRepresentations publishNew(ENTITY_TYPE, planned.id, planned, CharacterCard.serializer(),
                    projection::published, checkCommitAllowed, retainedSourceOwner = owner)
            }
            val (raw, before) = characterCardEditPayload(origins.source, storage.json,
                boundTargetId = planned.id.takeIf { current != null })
            if (current == null && planned.id == before.id)
                throw IOException("原角色卡已删除，未重新创建；新副本必须使用新身份")
            if (current != null) {
                val baseline = if (origins.source.entityType == "edit_drafts")
                    baseUnownedHash ?: fingerprint(raw, CharacterCard.serializer())
                else fingerprint(raw, CharacterCard.serializer())
                if (fingerprint(file(ENTITY_TYPE, planned.id), CharacterCard.serializer()) != baseline)
                    throw IOException("原角色卡扩展数据已变化，未覆盖；请保留新副本")
                if (origins.source.entityType == ENTITY_TYPE && !allowOwnedOverwrite &&
                    withoutDerivedState(current) != withoutDerivedState(before))
                    throw IOException("原角色卡内容已变化，未覆盖；请重新打开或明确覆盖")
            }
            val rendered = renderEditedRepresentation(raw, before, planned, CharacterCard.serializer(), origins)
            var saved: EntityEditRecord<CharacterCard>? = null
            publish(ENTITY_TYPE, planned.id, planned, CharacterCard.serializer(), rendered, planned,
                requireMissing = expectedTarget == null, preserveAllUnowned = true,
                onPublished = projection::published, onPublishedEdit = { saved = it },
                retainedSourceOwner = owner, checkCommitAllowed = checkCommitAllowed)
            checkNotNull(saved)
        }
    }

    /** A completed history rename may consume its task. Adopt a later receipt
     * only when its user fields, row order and unmodeled payload still match. */
    internal suspend fun compatibleEditorReceipt(saved: EntityEditRecord<CharacterCard>, owner: RetainedEntitySource.Owner): EntityEditRecord<CharacterCard> {
        val latest = getForEdit(saved.value.id, owner) ?: throw IOException("角色卡已保存，但随后被删除，请重新打开")
        if (latest.source.rawSha256 == saved.source.rawSha256 ||
            (latest.unownedFingerprint == saved.unownedFingerprint &&
                withoutDerivedState(latest.value).copy(pendingSpeakerRenameTasks = emptyList()) ==
                withoutDerivedState(saved.value).copy(pendingSpeakerRenameTasks = emptyList()))) return latest
        latest.source.retained?.release()
        throw IOException("角色卡已保存，但随后内容又变化，请重新打开；未覆盖较新数据")
    }

    internal fun sameEditorUserContent(left: CharacterCard, right: CharacterCard): Boolean =
        withoutDerivedState(left).copy(pendingSpeakerRenameTasks = emptyList()) ==
            withoutDerivedState(right).copy(pendingSpeakerRenameTasks = emptyList())

    /** These fields are outputs of indexing, not a concurrent user edit. */
    private fun withoutDerivedState(card: CharacterCard) = card.copy(
        updatedAt = 0, ragIndexStatus = "", ragIndexDone = 0, ragIndexTotal = 0,
        ragIndexMessage = null, ragIndexedAt = null,
        customDocuments = card.customDocuments.map { document -> document.copy(
            contentHash = null, indexedHash = null, ragStatus = "", ragChunkCount = 0,
            ragIndexedAt = null, ragError = null
        ) }
    )

    suspend fun update(card: CharacterCard) {
        val updated = card.copy(updatedAt = System.currentTimeMillis())
        save(updated)
    }

    suspend fun delete(id: String) {
        storage.deleteEntityWithPublication<CharacterCard>(ENTITY_TYPE, id, requireSuccess = true, onRemoved = { projection.removed(id) })
    }

    internal suspend fun deleteWhen(id: String, matches: (CharacterCard) -> Boolean): Boolean {
        if (!storage.deleteEntityWhenWithPublication(ENTITY_TYPE, id, CharacterCard.serializer(), matches) { projection.removed(id) }) return false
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
