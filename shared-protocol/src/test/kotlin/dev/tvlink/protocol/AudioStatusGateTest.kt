package dev.tvlink.protocol
import org.junit.Assert.*
import org.junit.Test
class AudioStatusGateTest {
    @Test fun lateInitializationAndHeadCannotOverwriteFailure() {
        val g=AudioStatusGate()
        assertTrue(g.accept(1,1,"FAILED_CAPTURE"));assertFalse(g.accept(1,1,"INITIALIZING_PLAYBACK"));assertFalse(g.accept(1,1,"PLAYBACK_HEAD_ADVANCING_UNVERIFIED_AUDIBLE"))
        assertTrue(g.accept(2,1,"INITIALIZING"));assertTrue(g.accept(2,1,"UNSUPPORTED_AUDIO"));assertFalse(g.accept(2,1,"SILENT_SAMPLES_SENT"))
    }
    @Test fun queuedStatusMustStillBeCurrent() {
        val g=AudioStatusGate();g.accept(1,1,"INITIALIZING");g.accept(1,1,"FAILED_AUDIO")
        assertFalse(g.matches(1,1,"INITIALIZING"));assertTrue(g.matches(1,1,"FAILED_AUDIO"))
    }
}
