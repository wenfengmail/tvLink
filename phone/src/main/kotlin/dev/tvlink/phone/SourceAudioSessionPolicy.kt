package dev.tvlink.phone

/** Renewal metadata never changes the immutable write-before restoration record. */
internal class SourceAudioSessionPolicy(val started: Long) {
    val limit = started + 60_000
    var deadline = started + 8_000; private set
    var sequence = 0L; private set
    private var last = started
    private var closed = false
    // Numeric observation only; never used to admit or extend a lease.
    fun numbers(now: Long, seq: Long) = "seq=$seq expectedSeq=${sequence+1} last=$last now=$now deadline=$deadline limit=$limit delta=${now-last} closed=$closed"
    fun accepts(now: Long, seq: Long, valid: Boolean): Boolean =
        !closed && valid && now >= last + 2_000 && now < deadline && now < limit && seq == sequence + 1
    fun commit(now: Long, seq: Long, valid: Boolean, clock: () -> Long = { now }, persist: (Long) -> Boolean): Boolean {
        if (!accepts(now, seq, valid)) return false
        val next = minOf(now + 8_000, limit)
        val persisted=try { persist(next) } catch(_: Exception) { false }
        // A late Binder/journal completion never revives an expired or closed guard.
        if (!persisted || closed || clock() >= deadline || clock() >= limit) { closed = true; return false }
        deadline = next; sequence = seq; last = now
        return true
    }
    fun expired(now: Long) = closed || now >= deadline || now >= limit
    fun close() { closed = true }
    companion object {
        fun flags(short: Boolean, session: Boolean) = short.xor(session)
    }
}
