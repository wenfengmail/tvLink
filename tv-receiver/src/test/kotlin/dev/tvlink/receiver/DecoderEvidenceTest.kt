package dev.tvlink.receiver

import dev.tvlink.protocol.CodecProgress
import org.junit.Assert.*
import org.junit.Test

class DecoderEvidenceTest {
    @Test fun `codec start does not imply decoder Surface callback BitsUT`() {
        val started = CodecProgress(advertised = true).configured().started()
        assertNotEquals(CodecProgress.Stage.FRAME_CALLBACK, started.stage)
        assertEquals(CodecProgress.Stage.FRAME_CALLBACK, started.frame().stage)
    }
}
