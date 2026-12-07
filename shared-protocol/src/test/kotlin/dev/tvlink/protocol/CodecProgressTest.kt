package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test

class CodecProgressTest {
    @Test fun `advertisement alone never advances observed stage BitsUT`() {
        val claimed = CodecProgress(advertised = true)
        assertEquals(CodecProgress.Stage.NOT_CONFIGURED, claimed.stage)
        assertSame(claimed, claimed.started())
        assertSame(claimed, claimed.frame())
    }

    @Test fun `start is distinct from an observed frame with no declaration BitsUT`() {
        val initial = CodecProgress(advertised = null)
        val configured = initial.configured()
        assertSame(configured, configured.frame())
        val started = configured.started()
        assertEquals(CodecProgress.Stage.STARTED, started.stage)
        val frame = started.frame()
        assertEquals(CodecProgress.Stage.FRAME_CALLBACK, frame.stage)
        assertNull(frame.advertised)
        assertSame(frame, frame.configured())
    }
}
