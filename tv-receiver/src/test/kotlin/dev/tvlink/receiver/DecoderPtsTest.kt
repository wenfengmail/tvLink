package dev.tvlink.receiver

import org.junit.Assert.*
import org.junit.Test

class DecoderPtsTest {
    @Test fun `reordered output and repeated renders join exact source PTS BitsUT`() {
        val map = DecoderPts(15, 3)
        map.queued(1, 2400)
        map.queued(2, 2433)
        map.queued(3, 2416)
        assertEquals(3L, map.find(15, 2416))
        assertEquals(0L, map.renderedCount(3))
        assertEquals(3L, map.find(15, 2416, rendered = true))
        assertEquals(3L, map.find(15, 2416, rendered = true))
        assertEquals(2L, map.renderedCount(3))
        assertEquals(1L, map.find(15, 2400))
        assertEquals(DecoderPts.MISSING, map.find(15, 2415))
    }

    @Test fun `identical PTS is ambiguous within a request and zero PTS is valid BitsUT`() {
        val map = DecoderPts(19, 2)
        map.queued(1, 0)
        assertEquals(1L, map.find(19, 0, rendered = true))
        map.queued(2, 0)
        assertEquals(DecoderPts.AMBIGUOUS, map.find(19, 0, rendered = true))
        assertEquals(1L, map.renderedCount(1))
        assertEquals(0L, map.renderedCount(2))
        assertEquals(0L, map.queued(3, Long.MAX_VALUE - 1))
        assertEquals(2L, map.queued(4, Long.MAX_VALUE - 2))
        assertEquals(DecoderPts.MISSING, map.find(19, 0))
    }

    @Test fun `canceled old generation cannot attribute its callback to new request BitsUT`() {
        val oldHandoff = CodecHandoff<Long> { 1 }
        val pending = checkNotNull(oldHandoff.offer(8, 55, 100))
        assertSame(pending, oldHandoff.close())
        assertNull(oldHandoff.claim(8))
        assertNull(oldHandoff.claim(9))
        val current = DecoderPts(9, 1)
        current.queued(1, 500)
        assertEquals(DecoderPts.OLD_REQUEST, current.find(8, 500, rendered = true))
        assertEquals(0L, current.renderedCount(1))
        assertEquals(1L, current.find(9, 500, rendered = true))
        assertEquals(1L, current.renderedCount(1))
    }
}
