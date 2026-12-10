package com.example.chatbar.domain.draft

import com.example.chatbar.data.local.EntityEditSource
import com.example.chatbar.data.local.EntityItemOrigins
import java.util.UUID

/** Row tokens follow actual editor operations. DTO equality or repeated IDs
 * cannot tell which old row survived an edit followed by deletion. */
internal class WorldBookEditorOrigins {
    data class Snapshot(val source: EntityEditSource?, val tokens: List<String>, val origins: EntityItemOrigins?, val generation: Long)
    private var source: EntityEditSource? = null
    private val tokens = mutableListOf<String>()
    private var sourceIndices: Map<String, Int> = emptyMap()
    private var generation = 0L

    fun reset(source: EntityEditSource?, size: Int) {
        generation++
        this.source = source
        tokens.clear(); repeat(size) { tokens += UUID.randomUUID().toString() }
        sourceIndices = if (source == null) emptyMap() else tokens.withIndex().associate { it.value to it.index }
    }

    fun appended() { tokens += UUID.randomUUID().toString() }
    fun removed(index: Int) { tokens.removeAt(index) }

    /** Existing bulk-create/import implementations only edit the existing prefix
     * in place and append new entries; fill preserves the entire order. */
    fun appendedToSize(size: Int) {
        require(size >= tokens.size)
        repeat(size - tokens.size) { appended() }
    }

    fun snapshot(size: Int): Snapshot {
        check(size == tokens.size) { "条目变更未携带来源，未写入文件" }
        val rows = tokens.toList()
        return Snapshot(source, rows, source?.let {
            EntityItemOrigins(it, mapOf("/entries" to rows.map(sourceIndices::get)))
        }, generation)
    }

    /** A draft can finish while newer edits are pending. Rebase by operation
     * tokens from the saved snapshot, never by matching the edited row bodies. */
    fun adoptPublished(source: EntityEditSource, saved: Snapshot): Boolean {
        if (saved.generation != generation) return false
        this.source = source
        sourceIndices = saved.tokens.withIndex().associate { it.value to it.index }
        return true
    }
}
