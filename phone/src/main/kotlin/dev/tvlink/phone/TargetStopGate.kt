package dev.tvlink.phone

/** First terminal cause wins. No video writer wait is allowed between revoke and intent. */
internal class TargetStopGate {
    @Volatile var ended = false
        private set
    @Volatile var error: String? = null
        private set

    @Synchronized fun stop(error: String?, revoke: () -> Unit, notifyNormal: () -> Unit,
                           endMedia: () -> Unit, publish: () -> Unit) {
        if (ended) return
        this.error = error
        ended = true
        revoke()
        try { if (error == null) notifyNormal() }
        finally { try { endMedia() } finally { publish() } }
    }
}
