package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test

class ProbeInputLatchTest {
    @Test fun `old key up cannot reach a new target or connection BitsUT`() {
        val input = ProbeInputLatch()
        val owner = Any()
        input.down(owner, 1)
        assertTrue(input.matches(owner, 1))
        assertFalse(input.matches(owner, 2))
        assertFalse(input.matches(Any(), 1))
        input.clear()
        assertFalse(input.matches(owner, 1))
        assertFalse(input.matches(null, 0))
    }

    @Test fun `wall key cannot turn into a target key before release BitsUT`() {
        val input = ProbeInputLatch()
        val owner = Any()
        input.down(owner, 0)
        assertTrue(input.matches(owner, 0))
        assertFalse(input.matches(owner, 1))
        input.clear()
        assertFalse(input.matches(owner, 0))
    }
}
