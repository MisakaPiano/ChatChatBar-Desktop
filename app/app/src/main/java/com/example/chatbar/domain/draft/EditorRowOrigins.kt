package com.example.chatbar.domain.draft

import androidx.compose.runtime.mutableStateListOf
import java.util.UUID

/** Position provenance follows actual mutations, never edited body/ID equality. */
internal class EditorRowOrigins<T> : AbstractMutableList<T>() {
    private data class Row<T>(val value: T, val origin: Int?, val hasUnowned: Boolean = false, val token: String = UUID.randomUUID().toString())
    data class Snapshot(val tokens: List<String>, val origins: List<Int?>, val generation: Long)
    private val rows = mutableStateListOf<Row<T>>()
    private var generation = 0L
    private var baselineTokens: List<String> = emptyList()
    fun hasStructureChanges(): Boolean = rows.map { it.token } != baselineTokens
    override val size: Int get() = rows.size
    override fun get(index: Int): T = rows[index].value
    override fun set(index: Int, element: T): T {
        val previous = rows[index]; rows[index] = previous.copy(value = element); return previous.value
    }
    override fun add(index: Int, element: T) { rows.add(index, Row(element, null)) }
    override fun removeAt(index: Int): T = rows.removeAt(index).value
    fun reset(values: List<T>, sourceIndices: List<Int?>, unowned: List<Boolean> = List(values.size) { false }) {
        require(values.size == sourceIndices.size && values.size == unowned.size)
        generation++
        val replacements = values.mapIndexed { index, value -> Row(value, sourceIndices[index], unowned[index]) }
        rows.clear(); rows.addAll(replacements)
        baselineTokens = rows.map { it.token }
    }
    fun hasUnowned(index: Int): Boolean = rows[index].hasUnowned
    fun tokenAt(index: Int): String = rows[index].token
    fun indexOfToken(token: String): Int = rows.indexOfFirst { it.token == token }
    fun snapshot(indices: List<Int> = rows.indices.toList()) = Snapshot(
        indices.map { rows[it].token }, indices.map { rows[it].origin }, generation)
    fun adoptPublished(saved: Snapshot, publishedPositions: List<Int?> = saved.tokens.indices.toList()): Boolean {
        if (saved.generation != generation) return false
        require(saved.tokens.size == publishedPositions.size)
        val indices = saved.tokens.zip(publishedPositions).toMap()
        for (i in rows.indices) rows[i] = rows[i].copy(origin = indices[rows[i].token])
        return true
    }
    /** Input positions are supplied by the operation before it changes the list. */
    fun replaceFromOperation(values: List<T>, inputIndices: List<Int?>) {
        require(values.size == inputIndices.size)
        require(inputIndices.filterNotNull().distinct().size == inputIndices.filterNotNull().size)
        val replacements = values.mapIndexed { i, value -> inputIndices[i]?.let { rows[it].copy(value = value) } ?: Row(value, null) }
        rows.clear(); rows.addAll(replacements)
    }
}
