package dev.tvlink.phone

import org.junit.Assert.*
import org.junit.Test

class SourceLifecycleGateTest {
    private val uid = 10101
    private val origin = 10_000_000_000L
    private fun ready(): SourcePostGate = SourcePostGate(uid, 3).also {
        assertTrue(it.post(uid, 3, 1920, 1080, 60_000, 0, origin, origin + 10, origin + 1_800_000_000_000L, origin + 20))
    }
    @Test fun `real pause after first post revokes boundary and late callbacks BitsUT`() {
        val gate = ready()
        assertTrue(gate.live(origin + 2_560_000))
        assertTrue(gate.terminal(uid, 3))
        assertFalse(gate.ready)
        assertFalse(gate.live(origin + 2_560_001))
        assertEquals(0, gate.boundary().size)
        assertFalse(gate.heartbeat(uid, 3, 15, 16, origin + 250_000_000, origin + 250_000_010))
        assertFalse(gate.post(uid, 3, 1920, 1080, 60_000, 1, origin + 20, origin + 30))
    }
    @Test fun `heartbeat requires progressing hardware posts and bounded receipt BitsUT`() {
        val gate = ready()
        assertTrue(gate.heartbeat(uid, 3, 15, 16, origin + 250_000_000, origin + 250_000_010))
        assertTrue(gate.live(origin + 1_000_000_000))
        assertFalse(gate.live(origin + 1_250_000_010))
        assertFalse(gate.heartbeat(uid, 3, 90, 91, origin + 1_500_000_000, origin + 1_500_000_010))
    }
    @Test fun `other UID display and old owner cannot terminate new gate BitsUT`() {
        val gate = ready()
        assertFalse(gate.terminal(uid + 1, 3))
        assertFalse(gate.terminal(uid, 4))
        assertFalse(gate.heartbeat(uid + 1, 3, 15, 16, origin + 250_000_000, origin + 250_000_010))
        assertTrue(gate.live(origin + 30))
        val old = ready(); old.close()
        assertFalse(old.heartbeat(uid, 3, 15, 16, origin + 250_000_000, origin + 250_000_010))
        assertTrue(gate.live(origin + 40))
    }
    @Test fun `replay excessive frequency future and impossible count fail closed BitsUT`() {
        for (fields in listOf(longArrayOf(0, 2, 250_000_000, 250_000_010),
            longArrayOf(15, 17, 250_000_000, 250_000_010), longArrayOf(15, 16, 250_000_000, 249_000_000),
            longArrayOf(1, 2, 20_000_000, 20_000_010))) {
            val gate = ready()
            assertFalse(gate.heartbeat(uid, 3, fields[0], fields[1], origin + fields[2], origin + fields[3]))
            assertFalse(gate.ready)
        }
    }
    @Test fun `first post alone expires and completed native window closes BitsUT`() {
        assertFalse(ready().live(origin + 1_000_000_020))
        assertFalse(ready().live(origin - 1))
        assertFalse(ready().live(origin + 1_800_000_000_000L))
    }
    @Test fun `pending first post and terminal are distinct for immediate startup failure BitsUT`() {
        val gate = SourcePostGate(uid, 3)
        assertEquals(0, gate.state(origin))
        gate.terminal(uid, 3)
        assertEquals(2, gate.state(origin + 1))
        assertEquals(1, ready().state(origin + 30))
        assertEquals(2, ready().state(origin + 1_000_000_020))
    }
    @Test fun `stop before first post is terminal and new request is independent BitsUT`() {
        val stopped = SourcePostGate(uid, 3)
        assertTrue(stopped.terminal(uid, 3))
        assertFalse(stopped.post(uid, 3, 1920, 1080, 60_000, 0, origin, origin + 10))
        assertTrue(ready().live(origin + 30))
    }
}
