package dev.tvlink.protocol

import dev.tvlink.protocol.SessionLaunches.Decision.*
import org.junit.Assert.*
import org.junit.Test

class SessionRequestsTest {
    @Test fun `fresh requests are positive increasing and not a global sequence BitsUT`() {
        val first = SessionRequestIds()
        val second = SessionRequestIds()
        val ids = List(32) { first.next() }
        assertTrue(ids.first() > 0)
        assertTrue(ids.zipWithNext().all { (old, new) -> new > old })
        assertFalse(second.next() in ids)
    }

    @Test fun `busy request and preceding requests stay stale after cleanup BitsUT`() {
        val gate = SessionLaunches()
        assertEquals(ACCEPT, gate.claim(410, true, false))
        assertEquals(BUSY, gate.claim(900, true, true))
        assertEquals(STALE, gate.claim(410, true, false))
        assertEquals(STALE, gate.claim(900, true, false))
        assertEquals(ACCEPT, gate.claim(901, true, false))
        assertEquals(ACCEPT, SessionLaunches().claim(410, true, false))
    }

    @Test fun `invalid launch cannot poison request order BitsUT`() {
        val gate = SessionLaunches()
        assertEquals(MALFORMED, gate.claim(0, true, false))
        assertEquals(MALFORMED, gate.claim(Long.MAX_VALUE, false, false))
        assertEquals(ACCEPT, gate.claim(5, true, false))
    }
}
