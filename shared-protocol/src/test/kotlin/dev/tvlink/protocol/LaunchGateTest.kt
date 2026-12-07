package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test

class LaunchGateTest {
    @Test fun `firstFrame accepts only the current request once BitsUT`() {
        val gate = LaunchGate()
        assertNull(gate.begin())
        gate.connect()
        val request = requireNotNull(gate.begin())
        assertEquals(LaunchGate.State.WAITING_FOR_FRAME, gate.state)
        assertNull(gate.begin())
        gate.connect()
        assertTrue(gate.firstFrame(request))
        assertEquals(LaunchGate.State.ACTIVE, gate.state)
        assertFalse(gate.firstFrame(request))
    }

    @Test fun `cancel and retry invalidate a delayed first frame BitsUT`() {
        val gate = LaunchGate()
        gate.connect()
        val cancelled = requireNotNull(gate.begin())
        gate.cancel()
        val current = requireNotNull(gate.begin())
        assertFalse(gate.firstFrame(cancelled))
        assertEquals(LaunchGate.State.WAITING_FOR_FRAME, gate.state)
        assertTrue(gate.firstFrame(current))
    }

    @Test fun `disconnect invalidates old requests even after reconnect BitsUT`() {
        val gate = LaunchGate()
        gate.connect()
        val old = requireNotNull(gate.begin())
        gate.disconnect()
        gate.cancel()
        assertEquals(LaunchGate.State.DISCONNECTED, gate.state)
        assertFalse(gate.firstFrame(old))
        gate.connect()
        val new = requireNotNull(gate.begin())
        assertFalse(gate.firstFrame(old))
        assertTrue(gate.firstFrame(new))
    }
}
