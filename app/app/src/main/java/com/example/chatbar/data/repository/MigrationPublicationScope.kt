package com.example.chatbar.data.repository

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/** Only this structured migration's post-write directory rereads are coalesced.
 * Every storage publication still updates the projection at its actual commit. */
internal class MigrationPublicationScope(val owners: Set<Any>) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<MigrationPublicationScope>
}

internal suspend fun migrationDefersReload(owner: Any): Boolean =
    currentCoroutineContext()[MigrationPublicationScope]?.owners?.contains(owner) == true

internal suspend fun <R> withMigrationPublication(
    owner: Any,
    revision: () -> Long,
    reconcile: suspend () -> Unit,
    block: suspend () -> R,
): R {
    val previous = currentCoroutineContext()[MigrationPublicationScope]
    if (previous?.owners?.contains(owner) == true) return block()
    val before = revision()
    try {
        return withContext(MigrationPublicationScope(previous?.owners.orEmpty() + owner)) { block() }
    } finally {
        // Include accepted, declined and interrupted writes. An unchanged clean
        // migration does not acquire an extra full-directory read. This does not
        // replace the per-commit callbacks or suppress another coroutine's reload.
        if (revision() != before) withContext(NonCancellable) { reconcile() }
    }
}
