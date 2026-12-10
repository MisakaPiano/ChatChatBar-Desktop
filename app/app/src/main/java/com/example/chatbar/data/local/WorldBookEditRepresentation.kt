@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
package com.example.chatbar.data.local

import com.example.chatbar.data.local.entity.EditorDraft
import com.example.chatbar.data.local.entity.EditorDraftType
import com.example.chatbar.data.local.entity.WorldBook
import java.io.File
import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream

/** Only the declared WorldBook source or its real draft payload may supply data. */
internal fun JsonFileStorage.LockedEntityRepresentations.worldBookEditPayload(
    source: EntityEditSource, json: Json
): Pair<File, WorldBook> = when {
    source.entityType == "world_books" && source.payloadField == null -> {
        val original = sourceFile(source)
        val book = original.inputStream().buffered().use { json.decodeFromStream(WorldBook.serializer(), it) }
        if (book.id != source.id) throw IOException("世界书来源身份不一致")
        original to book
    }
    source.entityType == "edit_drafts" && source.payloadField == "worldBookPayload" -> {
        val original = sourceFile(source)
        val draft = original.inputStream().buffered().use { json.decodeFromStream(EditorDraft.serializer(), it) }
        if (draft.id != source.id || draft.entityType != EditorDraftType.WORLD_BOOK || draft.worldBookPayload == null)
            throw IOException("原草稿不是声明的世界书来源")
        captureEditField(source, EditorDraft.serializer()) to draft.worldBookPayload
    }
    else -> throw IOException("不支持的世界书编辑来源，原件未修改")
}
