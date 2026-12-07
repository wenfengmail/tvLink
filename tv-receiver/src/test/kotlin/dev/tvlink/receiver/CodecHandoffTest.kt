package dev.tvlink.receiver

import org.junit.Assert.*
import org.junit.Test

class CodecHandoffTest {
    @Test fun `full slot does not evict a pending or codec owned frame BitsUT`() {
        val handoff = CodecHandoff<String> { 1 }
        val first = checkNotNull(handoff.offer(2, "reference", 10))
        assertNull(handoff.offer(2, "later", 10))
        assertSame(first, handoff.claim(2))
        assertNull(handoff.claim(2))
        assertNull(handoff.offer(2, "later", 10))
        handoff.complete(first)
        val next = checkNotNull(handoff.offer(2, "later", 10))
        handoff.complete(first)
        assertSame(next, handoff.claim(2))
    }

    @Test fun `old request and expired record cannot be enqueued to decoder BitsUT`() {
        var now = 5L
        val handoff = CodecHandoff<String> { now }
        val old = checkNotNull(handoff.offer(3, "old", 8))
        assertNull(handoff.claim(4))
        now = 8
        assertNull(handoff.claim(3))
        assertSame(old, handoff.close())
        assertNull(handoff.claim(3))
        assertNull(handoff.offer(4, "new", 20))
        val newRequest = CodecHandoff<String> { now }
        assertNull(newRequest.offer(4, "already expired", 8))
        val fresh = checkNotNull(newRequest.offer(4, "new", 20))
        assertSame(fresh, newRequest.claim(4))
    }
}
