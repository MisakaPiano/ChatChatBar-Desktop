package com.example.chatbar.data.repository

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/** Known DTO projection of committed files. A reload must not overwrite a newer
 * publication with the snapshot it read before that publication. Revision and
 * contents form one CAS value, including when contents later return to A. */
internal class PublishedEntityCache<T>(
    private val order: Comparator<T>, private val identity: (T) -> String
) {
    private data class Snapshot<T>(val revision: Long, val values: List<T>)
    private val state = MutableStateFlow(Snapshot<T>(0, emptyList()))
    val values: Flow<List<T>> = state.map { it.values }.distinctUntilChanged()
    val current: List<T> get() = state.value.values

    fun published(value: T) {
        state.update { before ->
            Snapshot(before.revision + 1,
                (before.values.filterNot { identity(it) == identity(value) } + value).sortedWith(order))
        }
    }

    fun removed(id: String) {
        state.update { Snapshot(it.revision + 1, it.values.filterNot { value -> identity(value) == id }) }
    }

    suspend fun reload(load: suspend () -> List<T>) {
        while (true) {
            currentCoroutineContext().ensureActive()
            val before = state.value
            val loaded = load().sortedWith(order)
            if (state.compareAndSet(before, Snapshot(before.revision + 1, loaded))) return
        }
    }
}
