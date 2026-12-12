package com.example.chatbar.domain.draft

import com.example.chatbar.data.local.entity.CharacterInfo
import kotlinx.serialization.Serializable

@Serializable
data class CharacterOpenModalState(
    val kind: CharacterOpenModalKind,
    val character: CharacterInfo? = null,
    val documentId: String? = null,
    val documentName: String = "",
    val documentContent: String = "",
    /** Position in the characterPayload saved in this same draft. Null is legacy/unresolved. */
    val characterRowIndex: Int? = null,
    /** Explicit creation is separate from an existing row whose ID repeats. */
    val characterIsNew: Boolean? = null,
    /** Position in this same draft's characterPayload.customDocuments, never an ID lookup. */
    val documentRowIndex: Int? = null,
    /** A tracked selection that has disappeared must not fall back to legacy ID recovery. */
    val documentSelectionTracked: Boolean = false
)

@Serializable
enum class CharacterOpenModalKind {
    CHARACTER,
    NEW_DOCUMENT,
    EDIT_DOCUMENT
}
