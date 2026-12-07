package dev.tvlink.receiver

import org.junit.Assert.*
import org.junit.Test

class ReturnAlignmentTest {
    @Test fun `current ready callback allowed but late callback and old input rejected BitsUT`() {
        val state = ReturnAlignment(40)
        assertTrue(state.allowsCallback(40))
        assertFalse(state.allowsCallback(39))
        assertTrue(state.intent(40, 0))
        assertFalse(state.allowsCallback(40))
        val next = ReturnAlignment(41)
        assertFalse(next.allowsCallback(40))
        assertTrue(next.allowsCallback(41))
        assertTrue(next.eof(41, 0))
        assertFalse(next.allowsCallback(41))
        assertFalse(next.cleanup(40))
        assertTrue(next.awaitingIntent)
    }

    @Test fun `intent before EOF waits for cleanup without failure BitsUT`() {
        val state = ReturnAlignment(41)
        assertTrue(state.intent(41, 0))
        assertFalse(state.eof(41, 1))
        assertTrue(state.normal)
        assertFalse(state.cleanupReceived)
        assertTrue(state.cleanup(41))
        assertFalse(state.failed)
    }

    @Test fun `EOF before intent stays pending then resolves normal BitsUT`() {
        val state = ReturnAlignment(42)
        assertTrue(state.eof(42, 100))
        assertTrue(state.awaitingIntent)
        assertFalse(state.normal)
        assertTrue(state.intent(42, 100 + ReturnAlignment.ALIGN_NS - 1))
        assertFalse(state.awaitingIntent)
        assertFalse(state.expire(42, 100 + ReturnAlignment.ALIGN_NS))
        assertTrue(state.cleanup(42))
        assertTrue(state.normal)
    }

    @Test fun `unannounced EOF fails at exact 200ms even with cleanup BitsUT`() {
        val state = ReturnAlignment(43)
        assertTrue(state.eof(43, 0))
        assertTrue(state.cleanup(43))
        assertTrue(state.awaitingIntent)
        assertFalse(state.normal)
        assertFalse(state.expire(43, ReturnAlignment.ALIGN_NS - 1))
        assertTrue(state.expire(43, ReturnAlignment.ALIGN_NS))
        assertTrue(state.failed)
        assertFalse(state.normal)
        assertFalse(state.intent(43, ReturnAlignment.ALIGN_NS + 1))
    }

    @Test fun `late intent before scheduled callback cannot erase failure BitsUT`() {
        val state = ReturnAlignment(44)
        assertTrue(state.eof(44, 0))
        assertFalse(state.intent(44, ReturnAlignment.ALIGN_NS))
        assertTrue(state.awaitingIntent)
        assertTrue(state.expire(44, ReturnAlignment.ALIGN_NS + 10))
        assertFalse(state.intent(44, ReturnAlignment.ALIGN_NS + 11))
    }

    @Test fun `repeated intent EOF cleanup do not restart bounds or callback BitsUT`() {
        val state = ReturnAlignment(45)
        assertTrue(state.eof(45, 0))
        assertFalse(state.eof(45, ReturnAlignment.ALIGN_NS - 1))
        assertTrue(state.intent(45, 1))
        assertFalse(state.intent(45, 2))
        assertTrue(state.cleanup(45))
        assertFalse(state.cleanup(45))
        assertFalse(state.expire(45, Long.MAX_VALUE))
    }

    @Test fun `stale request and stale cleanup cannot affect current return BitsUT`() {
        val state = ReturnAlignment(46)
        assertFalse(state.intent(45, 0))
        assertFalse(state.eof(45, 0))
        assertFalse(state.cleanup(45))
        assertFalse(state.cleanupReceived)
        assertFalse(state.expire(45, Long.MAX_VALUE))
        assertTrue(state.eof(46, 0))
        assertFalse(state.intent(45, 1))
        assertTrue(state.expire(46, ReturnAlignment.ALIGN_NS))
    }
}
