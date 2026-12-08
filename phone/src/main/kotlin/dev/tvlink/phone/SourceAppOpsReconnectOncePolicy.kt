package dev.tvlink.phone

/** One authorized recovery per activity; no retries and no authority to launch media. */
internal class SourceAppOpsReconnectOncePolicy {
    private var attempted = false
    private var cancelled = false
    private var generation = -1L
    private var deadline = 0L
    @Volatile var pending = false; private set
    @Synchronized fun wasAttempted(): Boolean = attempted
    @Synchronized fun begin(generation: Long, now: Long, authorized: Boolean, validJournal: Boolean): Boolean {
        if (attempted || cancelled || !authorized || !validJournal) return false
        attempted = true
        this.generation = generation
        deadline = now + 8000
        pending = true
        return true
    }
    @Synchronized fun accepts(generation: Long, now: Long, authorized: Boolean): Boolean =
        pending && !cancelled && this.generation == generation && now < deadline && authorized
    @Synchronized fun complete(generation: Long, now: Long, authorized: Boolean, recovered: Boolean): Boolean {
        if (!accepts(generation, now, authorized)) return false
        pending = false
        return recovered
    }
    /** Binder work stays outside the policy monitor; readiness is still committed on UI. */
    fun recoverBeforeReady(generation: Long, now: () -> Long, authorized: () -> Boolean,
        uid: () -> Int, recover: () -> Boolean): Boolean {
        if (!accepts(generation, now(), authorized()) || uid() != 2000) return false
        if (!accepts(generation, now(), authorized()) || !recover()) return false
        return accepts(generation, now(), authorized())
    }
    @Synchronized fun cancel() { cancelled = true; pending = false }
}
