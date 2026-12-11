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
    private val sources = mutableMapOf<String, EntityEditRecord<EditorDraft>>()

    fun rememberSource(record: EntityEditRecord<EditorDraft>) { sources[record.value.id] = record }
    fun sourceOf(draft: EditorDraft): EntityEditSource? = sources[draft.id]?.takeIf { it.value == draft }?.source
    fun itemWitnessesOf(draft: EditorDraft): Map<String, List<String>> =
        sources[draft.id]?.takeIf { it.value == draft }?.itemWitnesses.orEmpty()

    suspend fun saveWorldBook(repository: EditorDraftRepository, draft: EditorDraft, expected: EditorDraft?,
        origins: EntityItemOrigins?, checkCommitAllowed: () -> Unit
    ): EntityEditRecord<EditorDraft>? {
        val saved = repository.saveWorldBookRepresentation(draft, expected, expected?.let(::sourceOf), origins, checkCommitAllowed)
            ?: return null
        previous = expected?.takeIf { it.id != saved.value.id } ?: previous
        current = saved.value
        rememberSource(saved)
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
