package dev.tvlink.receiver

import dev.tvlink.protocol.MediaBinding
import dev.tvlink.protocol.MediaRebindState
import org.junit.Assert.*
import org.junit.Test

class TvMediaRebindOwnershipTest {
    @Test fun `late decoder error cannot invalidate newer codec in the same socket generation BitsUT`() {
        val media = MediaRebindState("A".repeat(32), 71, true)
        val decoder = DecoderEpoch(); decoder.begin(71)
        assertTrue(decoder.activate(71, 1)); assertTrue(media.configIdr(1, true)); assertTrue(media.firstFrame(media.binding))
        assertTrue(media.callback(1) && decoder.accepts(71, 1))
        decoder.invalidate(71); assertTrue(decoder.activate(71, 2))
        assertFalse(media.callback(1) && decoder.accepts(71, 1))
        assertTrue(media.callback(1) && decoder.accepts(71, 2))
        assertEquals(MediaRebindState.Phase.ACTIVE, media.state)
    }
    @Test fun `media generation and codec epoch both gate callbacks before and after rebind BitsUT`() {
        val media = MediaRebindState("A".repeat(32), 71, true)
        val decoder = DecoderEpoch(); decoder.begin(71); decoder.activate(71, 1)
        media.configIdr(1, true); media.firstFrame(media.binding)
        val old = media.binding
        assertEquals(MediaRebindState.Decision.START, media.failure(old.copy(cause = MediaBinding.Cause.EOF), true, true))
        assertFalse(media.callback(1) && decoder.accepts(71, 1))
        decoder.invalidate(71)
        val token = media.binding
        media.resourcesReleased(token, true); media.offered(token); media.bound(token); media.ready(token)
        assertFalse(decoder.activate(71, 1))
        assertTrue(decoder.activate(71, 2))
        assertFalse(media.callback(1) && decoder.accepts(71, 2))
        assertTrue(media.callback(2) && decoder.accepts(71, 2))
        assertFalse(media.firstFrame(old)); media.configIdr(2, true); assertTrue(media.firstFrame(token))
        media.cancel()
        assertFalse(media.callback(2) && decoder.accepts(71, 2))
    }
}
