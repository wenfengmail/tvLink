package dev.tvlink.protocol
import org.junit.Assert.*
import org.junit.Test
class AudioSampleDeadlineTest {
    @Test fun emptyStreamExpiresAtBoundAndActualSampleRestartsBound() {
        val d=AudioSampleDeadline(100)
        assertFalse(d.expired(2_000_000_099));assertTrue(d.expired(2_000_000_100))
        d.sample(2_000_000_100);assertFalse(d.expired(4_000_000_099));assertTrue(d.expired(4_000_000_100))
    }
}
