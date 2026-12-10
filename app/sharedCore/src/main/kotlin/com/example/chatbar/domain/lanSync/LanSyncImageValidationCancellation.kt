package com.example.chatbar.domain.lanSync

import java.io.InterruptedIOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.ensureActive

/** Carries caller cancellation only to explicit, read-only image validation checks.
 * It does not replace the NonCancellable Job protecting authorized native writes. */
object LanSyncImageValidationCancellation {
    private val caller = ThreadLocal<Job?>()
    internal fun context(job: Job?) = caller.asContextElement(job)

    fun checkActive() {
        caller.get()?.ensureActive()
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("SYNC_IMAGE_CODEC_INTERRUPTED")
    }
}
