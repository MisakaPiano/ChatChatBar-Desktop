@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
package com.example.chatbar.data.local

import com.example.chatbar.data.local.entity.EditorDraft
import com.example.chatbar.data.local.entity.EditorDraftType
import com.example.chatbar.data.local.entity.CharacterCard
import java.io.File
import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream

internal class CharacterCardEditTargetMismatchException : IOException(
    "编辑来源不属于当前角色卡，未覆盖；请保留为新副本"
)

/** Only the declared CharacterCard source or its real draft payload may supply data.
 * A non-null bound target requires that identity. Null is an explicitly new,
 * unbound destination, whose publication still has its own missing-target/CAS guard.
 */
internal fun JsonFileStorage.LockedEntityRepresentations.characterCardEditPayload(
    source: EntityEditSource, json: Json, boundTargetId: String? = null
): Pair<File, CharacterCard> = when {
    source.entityType == "character_cards" && source.payloadField == null -> {
        val original = sourceFile(source)
        val book = original.inputStream().buffered().use { json.decodeFromStream(CharacterCard.serializer(), it) }
        if (book.id != source.id) throw IOException("角色卡来源身份不一致")
        if (boundTargetId != null && book.id != boundTargetId)
            throw CharacterCardEditTargetMismatchException()
        original to book
    }
    source.entityType == "edit_drafts" && source.payloadField == "characterPayload" -> {
        val original = sourceFile(source)
        val draft = original.inputStream().buffered().use { json.decodeFromStream(EditorDraft.serializer(), it) }
        if (draft.id != source.id || draft.entityType != EditorDraftType.CHARACTER_CARD || draft.characterPayload == null)
            throw IOException("原草稿不是声明的角色卡来源")
        if (boundTargetId != null &&
            (draft.targetId != boundTargetId || draft.characterPayload.id != boundTargetId))
            throw CharacterCardEditTargetMismatchException()
        captureEditField(source, EditorDraft.serializer()) to draft.characterPayload
    }
    else -> throw IOException("不支持的角色卡编辑来源，原件未修改")
}
