package dev.tvlink.phone

import java.util.concurrent.Executor

/** One submission per immutable target owner. The short lock never covers worker/socket work. */
internal class UiReturnSubmission {
    @Volatile private var requested = false
    val pending: Boolean get() = requested

    @Synchronized fun allowActivation(action: () -> Unit) {
        if (!requested) action()
    }

    fun submit(worker: Executor, revoke: () -> Unit, valid: () -> Boolean,
               action: () -> Unit, failed: (Exception) -> Unit) {
        synchronized(this) {
            if (requested) return
            requested = true
            revoke()
        }
        try {
            worker.execute {
                try { if (valid()) action() }
                catch (failure: Exception) { failed(failure) }
            }
        } catch (failure: java.util.concurrent.RejectedExecutionException) {
            // Includes a full bounded queue and shutdown. Never retry on the caller thread.
            failed(failure)
        }
    }
}
