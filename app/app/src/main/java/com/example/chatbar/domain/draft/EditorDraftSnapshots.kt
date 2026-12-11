package com.example.chatbar.domain.draft

import com.example.chatbar.data.local.entity.EditorDraft
import com.example.chatbar.data.local.EntityEditRecord
import com.example.chatbar.data.local.EntityEditSource
import com.example.chatbar.data.local.EntityItemOrigins
import com.example.chatbar.data.repository.EditorDraftRepository

/** Keeps the exact source snapshot as a deleted entity's draft moves to the new-item slot. */
internal class EditorDraftSnapshots {
    var current: EditorDraft? = null
    private var previous: EditorDraft? = null
    // Equal DTOs can have different raw content/version. Capabilities belong to
    // the exact immutable snapshot returned by the repository, not its ID/value.
    private val sources = java.util.IdentityHashMap<EditorDraft, EntityEditRecord<EditorDraft>>()

    fun rememberSource(record: EntityEditRecord<EditorDraft>) { sources[record.value] = record }
    fun sourceOf(draft: EditorDraft): EntityEditSource? = sources[draft]?.source
    fun itemWitnessesOf(draft: EditorDraft): Map<String, List<String>> = sources[draft]?.itemWitnesses.orEmpty()
    fun payloadWitnessOf(draft: EditorDraft, field: String) = sources[draft]?.payloadWitnesses?.get(field)

    data class CharacterRemoval(val snapshots: List<EditorDraft>, val retainedNewerIds: Set<String>)

    /** A slot transition leaves the former slot until commit/discard. Remove
     * only our exact snapshots; a changed slot belongs to its newer writer.
     * Keep receipts until asset cleanup completes so a retry stays verifiable. */
    suspend fun removeCharacterRecords(repository: EditorDraftRepository, pending: EditorDraft?): CharacterRemoval {
        val selected = listOfNotNull(current ?: pending, previous).distinctBy { it.id }
        val retained = linkedSetOf<String>()
        for (draft in selected) {
            val source = checkNotNull(sourceOf(draft)) { "原草稿缺少原文版本，未清除" }
            if (!repository.deleteRepresentationIfUnchanged(draft, source) && repository.getForEdit(draft.id) != null)
                retained += draft.id
        }
        return CharacterRemoval(selected, retained)
    }

    fun finishCharacterRemoval(removal: CharacterRemoval) {
        if (removal.snapshots.any { it === current }) current = null
        if (removal.snapshots.any { it === previous }) previous = null
        removal.snapshots.forEach { sources.remove(it) }
    }

    private fun prunePublishedSources() {
        sources.keys.removeAll { it !== current && it !== previous }
    }

    suspend fun saveWorldBook(repository: EditorDraftRepository, draft: EditorDraft, expected: EditorDraft?,
        origins: EntityItemOrigins?, checkCommitAllowed: () -> Unit
    ): EntityEditRecord<EditorDraft>? {
        val saved = repository.saveWorldBookRepresentation(draft, expected, expected?.let(::sourceOf), origins, checkCommitAllowed)
            ?: return null
        previous = expected?.takeIf { it.id != saved.value.id } ?: previous
        current = saved.value
        rememberSource(saved)
        prunePublishedSources()
        return saved
    }

    suspend fun saveCharacter(repository: EditorDraftRepository, draft: EditorDraft, expected: EditorDraft?,
        origins: EntityItemOrigins?, checkCommitAllowed: () -> Unit
    ): EntityEditRecord<EditorDraft>? {
        val saved = repository.saveCharacterRepresentation(draft, expected, expected?.let(::sourceOf), origins, checkCommitAllowed)
            ?: return null
        previous = expected?.takeIf { it.id != saved.value.id } ?: previous
        current = saved.value
        rememberSource(saved)
        prunePublishedSources()
        return saved
    }

    suspend fun save(repository: EditorDraftRepository, draft: EditorDraft, expected: EditorDraft?): EditorDraft? {
        val saved = repository.saveIfUnchanged(draft, expected) ?: return null
        previous = expected?.takeIf { it.id != saved.id } ?: previous
        current = saved
        return saved
    }

    suspend fun remove(repository: EditorDraftRepository, pending: EditorDraft?) {
        listOfNotNull(current ?: pending, previous).distinctBy { it.id }.forEach { draft ->
            val source = sourceOf(draft)
            if (source == null) repository.deleteIfUnchanged(draft)
            else repository.deleteRepresentationIfUnchanged(draft, source)
        }
        current = null
        previous = null
        sources.clear()
    }
}
