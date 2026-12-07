package dev.tvlink.receiver

/** One normal-pair launch only. Persistent uniqueness remains SessionDebug.claim's job. */
internal class PairDebugOptIn(debug: Boolean, present: Boolean, private val value: String?,
                              recreated: Boolean) {
    private val requested = debug && present
    private var closed = requested && (recreated || value?.matches(Regex("[0-9a-f]{32}")) != true)

    fun invalidate() { if (requested) closed = true }

    /** A rejected explicit request throws; it can never become a silent unrecorded launch. */
    fun take(): String? {
        if (!requested) return null
        check(!closed) { "Debug run unavailable; open normal pairing with a fresh run identifier" }
        closed = true // before launch, including launch failure and cancellation
        return value
    }
}
