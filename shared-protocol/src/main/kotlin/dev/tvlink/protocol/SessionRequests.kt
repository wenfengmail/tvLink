package dev.tvlink.protocol

import java.security.SecureRandom

/** Positive, unpredictable IDs that still satisfy the existing wire's increasing-request rule. */
class SessionRequestIds {
    private var last = random.nextLong() and ((1L shl 62) - 1)

    fun next(): Long {
        val step = 1 + (random.nextInt().toLong() and 0xffff_ffffL)
        check(last <= Long.MAX_VALUE - step) { "Request IDs exhausted" }
        last += step
        return last
    }

    private companion object { val random = SecureRandom() }
}

/** Reader-side gate; a busy request is rejected and cannot be replayed after cleanup. */
class SessionLaunches {
    enum class Decision { ACCEPT, BUSY, STALE, MALFORMED }
    private var newest = 0L

    fun claim(id: Long, emptyPayload: Boolean, occupied: Boolean): Decision {
        if (id <= 0 || !emptyPayload) return Decision.MALFORMED
        if (id <= newest) return Decision.STALE
        newest = id
        return if (occupied) Decision.BUSY else Decision.ACCEPT
    }
}
