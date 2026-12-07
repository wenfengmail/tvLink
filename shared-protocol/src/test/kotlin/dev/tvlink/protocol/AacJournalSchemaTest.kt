package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test

class AacJournalSchemaTest {
    @Test fun `closed failure fields do not disclose arbitrary exception messages`() {
        val a = AacJournalSchema.failure(1, AacJournalSchema.Stage.H3SHELL_PIPE, SecurityException("private package token"))
        val b = AacJournalSchema.failure(1, AacJournalSchema.Stage.H3SHELL_PIPE, SecurityException("different private data"))
        assertArrayEquals(a, b); assertEquals(0L, a[2]); assertEquals(1L, a[3])
    }
    @Test fun `known missing format and pipe EOF retain distinct stage reason`() {
        val missing = AacJournalSchema.failure(1, AacJournalSchema.Stage.H5FORMAT_VERIFY,
            AacJournalSchema.FormatFailure(AacJournalSchema.Reason.FORMAT_MISSING))
        assertEquals(5L, missing[1]); assertEquals(2L, missing[2])
        val eof = AacJournalSchema.failure(2, AacJournalSchema.Stage.H4READ, java.io.EOFException())
        assertEquals(4L, eof[1]); assertEquals(4L, eof[2]); assertEquals(2L, eof[3])
        assertEquals(6, missing.size)
    }
    @Test fun `stage and reason codebooks are unique and bounded`() {
        assertEquals((1L..9L).toList(), AacJournalSchema.Stage.values().map { it.code })
        assertEquals((0L..22L).toList(), AacJournalSchema.Reason.values().map { it.code })
        assertEquals(2, AacJournalSchema.rows("stage_failure", 12, longArrayOf(1,3,0,1,17,18)).size)
    }

    @Test fun `fixed known failure reasons distinguish every former unsupported case`() {
        val cases = linkedMapOf("CODEC" to 10L, "INPUT_BUFFER" to 11L, "OUTPUT_SIZE" to 12L,
            "PRIMING_PTS" to 13L, "OUTPUT_PTS" to 14L, "ENCODER_AGE" to 15L, "ENCODER_DELAY" to 16L,
            "DECODER_AGE" to 17L, "DECODER_DELAY" to 18L, "TRACK_BUFFER" to 19L,
            "DECODED_PCM" to 20L, "DECODER_PTS" to 21L, "CONFIG_NOT_READY" to 22L)
        for ((name, reason) in cases) {
            val failure = AacJournalSchema.failure(1, AacJournalSchema.Stage.H7OUTPUT, IllegalStateException("UNSUPPORTED_AAC_" + name))
            assertEquals(reason, failure[2]); assertEquals(4L, failure[3])
            assertEquals(0L, AacJournalSchema.failure(1, AacJournalSchema.Stage.H7OUTPUT, IllegalStateException("UNSUPPORTED_AAC_" + name + " private"))[2])
        }
        assertEquals(6L, AacJournalSchema.Reason.UNSUPPORTED.code); assertEquals(6, AacJournalSchema.Reason.UNSUPPORTED.ordinal)
    }
    @Test fun `raw codec numeric fields retain negative PTS and exact pending keys`() {
        val values = longArrayOf(1, 9, -21333, 2, 512, 3, 42666, 64000, 85333, 42666)
        val rows = AacJournalSchema.rows("raw_codec_output", 7, values)
        assertEquals(3, rows.size)
        assertArrayEquals(values, rows.flatMap { it.drop(3) }.take(10).toLongArray())
    }
    @Test fun `multirow decoded head retains all8 fields and exact part identity`() {
        val rows = AacJournalSchema.rows("decoded_head", 7, LongArray(8) { it + 10L })
        assertArrayEquals(longArrayOf(122, 7, 0, 10, 11, 12, 13), rows[0])
        assertArrayEquals(longArrayOf(122, 7, 1, 14, 15, 16, 17), rows[1])
    }
    @Test fun `every event encodes exact field count and zero padding`() {
        for ((name, event) in AacJournalSchema.events) {
            val values = LongArray(event.words) { it + 1L }
            val rows = AacJournalSchema.rows(name, 0, values)
            assertArrayEquals(values, rows.flatMap { it.drop(3) }.take(event.words).toLongArray())
            assertTrue(rows.flatMap { it.drop(3) }.drop(event.words).all { it == 0L })
            assertThrows(IllegalArgumentException::class.java) { AacJournalSchema.rows(name, 0, LongArray(event.words + 1)) }
        }
        assertThrows(IllegalArgumentException::class.java) { AacJournalSchema.rows("pcm_row", 0, longArrayOf()) }
        assertThrows(IllegalArgumentException::class.java) { AacJournalSchema.rows("send", -1, LongArray(4)) }
    }
    @Test fun `AAC control extensions preserve previous record ordinals`() {
        assertEquals(44, SecureLink.Type.AAC_HELLO.ordinal)
        assertEquals(46, SecureLink.Type.AAC_AU.ordinal)
        assertEquals(47, SecureLink.Type.AAC_REQUEST.ordinal)
        assertEquals(48, SecureLink.Type.AAC_OFFER.ordinal)
    }
    @Test fun `AAC labels disclose lossy transport and audible unverified`() {
        val label = PhoneAudioStatusText.format("DEBUG_AAC_PLAYBACK_HEAD_ADVANCING_UNVERIFIED_AUDIBLE")
        assertTrue(label.contains("Debug AAC")); assertTrue(label.contains("192k")); assertTrue(label.contains("待确认"))
        assertFalse(PhoneAudioStatusText.format("PLAYBACK_HEAD_ADVANCING_UNVERIFIED_AUDIBLE").contains("AAC"))
    }
    @Test fun `direct pieces equal legacy rows for every event BitsUT`() {
        for ((name, event) in AacJournalSchema.events) {
            val values = LongArray(event.words) { if (it % 2 == 0) Long.MIN_VALUE + it else Long.MAX_VALUE - it }
            val expected = AacJournalSchema.rows(name, 19, values)
            var count = 0
            AacJournalSchema.emit(event.code, 19, values) { code, seq, part, a, b, c, d ->
                assertArrayEquals(expected[count++], longArrayOf(code, seq, part, a, b, c, d))
            }
            assertEquals(expected.size, count)
        }
    }
}
