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
    val characterIsNew: Boolean? = null
)

@Serializable
enum class CharacterOpenModalKind {
    CHARACTER,
    NEW_DOCUMENT,
    EDIT_DOCUMENT
}
