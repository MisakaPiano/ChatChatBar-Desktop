@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
package com.example.chatbar.data.local

import com.example.chatbar.data.local.entity.EditorDraft
import com.example.chatbar.data.local.entity.EditorDraftType
import com.example.chatbar.data.local.entity.WorldBook
import java.io.File
import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream

internal class WorldBookEditTargetMismatchException : IOException(
    "编辑来源不属于当前世界书，未覆盖；请保留为新副本"
)

/** Only the declared WorldBook source or its real draft payload may supply data.
 * A non-null bound target requires that identity. Null is an explicitly new,
 * unbound destination, whose publication still has its own missing-target/CAS guard.
 */
internal fun JsonFileStorage.LockedEntityRepresentations.worldBookEditPayload(
    source: EntityEditSource, json: Json, boundTargetId: String? = null
): Pair<File, WorldBook> = when {
    source.entityType == "world_books" && source.payloadField == null -> {
        val original = sourceFile(source)
        val book = original.inputStream().buffered().use { json.decodeFromStream(WorldBook.serializer(), it) }
        if (book.id != source.id) throw IOException("世界书来源身份不一致")
        if (boundTargetId != null && book.id != boundTargetId)
            throw WorldBookEditTargetMismatchException()
        original to book
    }
    source.entityType == "edit_drafts" && source.payloadField == "worldBookPayload" -> {
        val original = sourceFile(source)
        val draft = original.inputStream().buffered().use { json.decodeFromStream(EditorDraft.serializer(), it) }
        if (draft.id != source.id || draft.entityType != EditorDraftType.WORLD_BOOK || draft.worldBookPayload == null)
            throw IOException("原草稿不是声明的世界书来源")
        if (boundTargetId != null &&
            (draft.targetId != boundTargetId || draft.worldBookPayload.id != boundTargetId))
            throw WorldBookEditTargetMismatchException()
        captureEditField(source, EditorDraft.serializer()) to draft.worldBookPayload
    }
    else -> throw IOException("不支持的世界书编辑来源，原件未修改")
}
