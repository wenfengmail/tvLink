package dev.tvlink.phone

import dev.tvlink.protocol.TargetReadiness
import org.junit.Assert.*
import org.junit.Test

class SourceFrameGateTest {
    private val post = 28_099_657_611_987L
    private val times = longArrayOf(2, 0, 28_099_647_834_099L, post, 29_899_647_834_099L, post + 200_000)
    private val validUs = (post + 999) / 1000
    private fun gate() = SourceFrameGate(7).also { assertTrue(it.bind(7, times)) }

    @Test fun `stale observed first PTS is rejected BitsUT`() {
        val gate = gate()
        assertEquals(SourceFrameGate.Decision.BEFORE_POST, gate.accept(7, 28_099_134_465L, post + 10_000_000))
        assertEquals(1L, gate.rejected)
        assertEquals(SourceFrameGate.Decision.ACCEPT, gate.accept(7, validUs, post + 20_000_000))
    }

    @Test fun `microsecond truncation cannot admit before post BitsUT`() {
        val gate = gate()
        assertEquals(SourceFrameGate.Decision.BEFORE_POST, gate.accept(7, post / 1000, post + 10_000_000))
        assertEquals(SourceFrameGate.Decision.ACCEPT, gate.accept(7, validUs, post + 20_000_000))
    }

    @Test fun `nanoseconds milliseconds zero and overflow PTS fail closed BitsUT`() {
        for (pts in listOf(post, post / 1_000_000, 0L, -1L, Long.MAX_VALUE)) {
            assertNotEquals(SourceFrameGate.Decision.ACCEPT, gate().accept(7, pts, post + 10_000_000))
        }
    }

    @Test fun `post receipt or source window reversed is rejected BitsUT`() {
        for ((index, value) in listOf(3 to (times[2] - 1), 4 to post, 5 to (post - 1), 2 to -1L,
            3 to (times[2] + 1_000_000_001), 5 to (post + 1_000_000_001))) {
            assertFalse(SourceFrameGate(7).bind(7, times.copyOf().apply { this[index] = value }))
        }
    }

    @Test fun `version length slot and absent boundary are rejected BitsUT`() {
        assertFalse(SourceFrameGate(7).bind(7, times.copyOf(5)))
        assertFalse(SourceFrameGate(7).bind(7, times.copyOf().apply { this[0] = 1 }))
        assertFalse(SourceFrameGate(7).bind(7, times.copyOf().apply { this[1] = 108_000 }))
        assertEquals(SourceFrameGate.Decision.NO_BOUNDARY, SourceFrameGate(7).accept(7, validUs, post + 10_000_000))
    }

    @Test fun `future output and PTS reversal do not qualify BitsUT`() {
        val gate = gate()
        assertEquals(SourceFrameGate.Decision.FUTURE, gate.accept(7, validUs + 10_000, post + 1_000_000))
        assertEquals(SourceFrameGate.Decision.ACCEPT, gate.accept(7, validUs + 20_000, post + 30_000_000))
        assertEquals(SourceFrameGate.Decision.REVERSED, gate.accept(7, validUs + 19_000, post + 40_000_000))
        assertEquals(SourceFrameGate.Decision.REVERSED, gate.accept(7, validUs + 20_000, post + 50_000_000))
    }

    @Test fun `exclusive source end bound is enforced BitsUT`() {
        assertEquals(SourceFrameGate.Decision.AFTER_WINDOW, gate().accept(7, (times[4] + 999) / 1000, times[4] + 1_000_000))
        assertEquals(SourceFrameGate.Decision.ACCEPT, gate().accept(7, times[4] / 1000, times[4] + 1_000_000))
    }

    @Test fun `cancel disconnect and return reject outputs and rebind BitsUT`() {
        repeat(3) {
            val gate = gate()
            gate.close()
            assertEquals(SourceFrameGate.Decision.CLOSED, gate.accept(7, validUs, post + 10_000_000))
            assertFalse(gate.bind(7, times))
        }
    }

    @Test fun `different request retry and boundary replacement rejected BitsUT`() {
        val gate = gate()
        assertEquals(SourceFrameGate.Decision.REQUEST, gate.accept(8, validUs, post + 10_000_000))
        assertFalse(gate.bind(7, times))
        val retry = SourceFrameGate(8)
        assertFalse(retry.bind(7, times))
        assertEquals(SourceFrameGate.Decision.NO_BOUNDARY, retry.accept(8, validUs, post + 10_000_000))
        assertFalse(SourceFrameGate(0).bind(0, times))
    }

    @Test fun `boundary and UID receipt are immutable and closed with owner BitsUT`() {
        val source = SourcePostGate(10_101, 23)
        assertTrue(source.post(10_101, 23, 1920, 1080, 60_000, 0, times[2], post, times[4], times[5]))
        val copy = source.boundary()
        val gate = SourceFrameGate(7)
        assertTrue(gate.bind(7, copy))
        copy[3] = 1
        assertEquals(post, source.boundary()[3])
        assertEquals(SourceFrameGate.Decision.BEFORE_POST, gate.accept(7, post / 1000, post + 10_000_000))
        source.close()
        assertEquals(0, source.boundary().size)
    }

    @Test fun `current eligible output still waits TV callback and original eight seconds BitsUT`() {
        val gate = gate()
        val ready = TargetReadiness(7)
        assertFalse(ready.ready(7))
        assertEquals(SourceFrameGate.Decision.BEFORE_POST, gate.accept(7, post / 1000, post + 1_000_000))
        assertFalse(ready.ready(7))
        assertEquals(SourceFrameGate.Decision.ACCEPT, gate.accept(7, validUs, post + 2_000_000))
        assertFalse(ready.ready(7))
        assertFalse(ready.firstFrame(8, 7_999, 8_000))
        assertFalse(ready.firstFrame(7, 8_000, 8_000))
        assertTrue(ready.firstFrame(7, 7_999, 8_000))
        ready.stop()
        assertFalse(ready.firstFrame(7, 7_999, 8_000))
    }
}
