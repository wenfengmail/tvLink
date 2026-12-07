package dev.tvlink.receiver

import org.junit.Assert.*
import org.junit.Test

class DecoderEpochTest {
    @Test fun `expired codec cannot render or fail new epoch BitsUT`() {
        val gate = DecoderEpoch(); gate.begin(10); assertTrue(gate.activate(10,1))
        gate.invalidate(10)
        assertFalse(gate.accepts(10,1)); assertFalse(gate.accepts(10,0)); assertFalse(gate.activate(10,1))
        assertTrue(gate.activate(10,2)); assertFalse(gate.accepts(10,1)); assertTrue(gate.accepts(10,2))
    }
    @Test fun `new request rejects old activation and cleanup BitsUT`() {
        val gate = DecoderEpoch(); gate.begin(10); gate.activate(10,1)
        gate.invalidate(10); gate.begin(11)
        assertTrue(gate.activate(11,1)); assertFalse(gate.activate(10,2))
        gate.invalidate(10); assertTrue(gate.accepts(11,1)); assertFalse(gate.accepts(10,1))
        assertThrows(IllegalStateException::class.java) { gate.begin(10) }
    }
    @Test fun `session close rejects pending activation and late callbacks BitsUT`() {
        val gate = DecoderEpoch(); gate.begin(10); gate.activate(10,1); gate.close()
        assertFalse(gate.activate(10,2)); assertFalse(gate.accepts(10,1))
        assertThrows(IllegalStateException::class.java) { gate.begin(11) }
    }
    @Test fun `return without session close permits new request only BitsUT`() {
        val gate = DecoderEpoch(); gate.begin(10); gate.activate(10,1); gate.invalidate(10)
        assertFalse(gate.accepts(10,1)); gate.begin(11)
        assertFalse(gate.accepts(11,1)); assertTrue(gate.activate(11,1)); assertTrue(gate.accepts(11,1))
    }
}
