package dev.tvlink.protocol
import org.junit.Assert.*
import org.junit.Test
class AudioPlaybackEpochTest {
    @Test fun confirmedFlushSeparatesLifetimeAndEpoch() {
        val e=AudioPlaybackEpoch();e.transition();e.submit(960)
        assertEquals(480,e.queued(e.head(480)))
        e.transition();assertEquals(960,e.epochSubmitted)
        e.transition(true);assertEquals(0,e.epochSubmitted);assertEquals(960,e.lifetimeSubmitted)
        e.transition();e.submit(480);assertEquals(480,e.queued(e.head(0)))
        assertEquals(4,e.epoch);assertEquals(1,e.resets)
    }
    @Test fun unsignedHeadWrapIsExtendedWithinEpoch() {
        val e=AudioPlaybackEpoch();e.submit(0x100000010L)
        assertEquals(0xfffffff0L,e.head(-16));assertEquals(0x100000008L,e.head(8))
        assertEquals(8,e.queued(e.head(8)))
    }
    @Test fun unconfirmedSmallRegressionAndAheadHeadAreUnknown() {
        val e=AudioPlaybackEpoch();e.submit(10);assertEquals(-1,e.queued(e.head(20)))
        assertEquals(-1,e.head(19));e.transition(true);assertEquals(0,e.head(0))
    }
}
