package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test

class DiagnosticLoadTest {
    @Test fun `fixed 60 slot cadence accounts for exactly 30 megabytes over 30 seconds BitsUT`() {
        var now = 42_000L
        val start = now
        val pacer = DiagnosticLoad.Pacer(start)
        var bytes = 0L
        for (n in 1..DiagnosticLoad.RECORDS) {
            assertEquals(n, pacer.next({ now }, { now += it }))
            assertEquals(start + (n - 1) * DiagnosticLoad.NS / 60, now)
            bytes += DiagnosticLoad.size(n)
        }
        assertEquals(30_000_000, bytes)
        assertTrue(2 * bytes <= 64L * 1024 * 1024)
        assertNull(pacer.next({ now }, { fail("spent budget must not wait") }))
    }

    @Test fun `no catchup after stall and no work at hard stop BitsUT`() {
        var now = 1L
        val pacer = DiagnosticLoad.Pacer(now)
        assertEquals(1, pacer.next({ now }, { now += it }))
        now += 200_000_000
        assertEquals(13, pacer.next({ now }, { now += it }))
        assertEquals(14, pacer.next({ now }, { now += it }))
        assertTrue(now > 210_000_000)
        now = 30 * DiagnosticLoad.NS + 1
        assertNull(pacer.next({ now }, { fail("deadline must not wait") }))
    }

    @Test fun `stopped sender cannot emit from a parked slot BitsUT`() {
        val pacer = DiagnosticLoad.Pacer(0)
        assertEquals(1, pacer.next({ 0 }, {}))
        assertNull(pacer.next({ 0 }, { pacer.stop() }))
        assertNull(pacer.next({ 1 }, { fail("stopped pacer must not wait") }))
    }

    @Test fun `current session sequence size and hash are verified before counting BitsUT`() {
        val session = Any()
        val verifier = DiagnosticLoad.Verifier(session, 18)
        val first = DiagnosticLoad.publicRecord(1)
        val second = DiagnosticLoad.publicRecord(2)
        assertFalse(verifier.receive(Any(), 18, first))
        assertFalse(verifier.receive(session, 17, first))
        assertFalse(verifier.receive(session, 18, first.copyOf(first.size + 1)))
        assertFalse(verifier.receive(session, 18, first.copyOf().also { it[99] = 0 }))
        assertEquals(0, verifier.count)
        assertTrue(verifier.receive(session, 18, first))
        assertFalse(verifier.receive(session, 18, first))
        assertTrue(verifier.receive(session, 18, second))
        verifier.stop()
        assertFalse(verifier.receive(session, 18, DiagnosticLoad.publicRecord(3)))
        assertEquals(first.size.toLong() + second.size, verifier.bytes)
    }
}
