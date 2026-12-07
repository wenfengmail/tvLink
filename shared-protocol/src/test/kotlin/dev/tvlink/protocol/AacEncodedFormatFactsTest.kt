package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test

class AacEncodedFormatFactsTest {
    private fun measured() = mutableMapOf<String, Any?>("mime" to "audio/mp4a-latm", "sample-rate" to 48000,
        "channel-count" to 2, "bitrate" to 192000, "csd-0" to byteArrayOf(0x11, 0x90.toByte()))
    private fun reject(fields: Map<String, Any?>, reason: AacJournalSchema.Reason) {
        val e = assertThrows(AacJournalSchema.FormatFailure::class.java) { AacEncodedFormatFacts.verify(fields) }
        assertEquals(reason, e.reason)
    }
    @Test fun `measured phase2 missing profile accepts actual LC ASC without fabricated metadata`() {
        val fields = measured()
        assertArrayEquals(byteArrayOf(0x11, 0x90.toByte()), AacEncodedFormatFacts.verify(fields))
        assertEquals(-1, AacEncodedFormatFacts.profileMetadata(fields)); assertFalse(fields.containsKey("aac-profile"))
    }
    @Test fun `present LC profile and metadata remain actual`() {
        val fields = measured().apply { put("aac-profile", 2) }
        assertArrayEquals(byteArrayOf(0x11, 0x90.toByte()), AacEncodedFormatFacts.verify(fields))
        assertEquals(2, AacEncodedFormatFacts.profileMetadata(fields))
    }
    @Test fun `all required actual fields still reject absence`() {
        for (key in listOf("mime", "sample-rate", "channel-count", "bitrate", "csd-0"))
            reject(measured().apply { remove(key) }, AacJournalSchema.Reason.FORMAT_MISSING)
    }
    @Test fun `wrong mime rate channels and bitrate reject`() {
        for ((key, value) in listOf("mime" to "audio/raw", "sample-rate" to 44100, "channel-count" to 1, "bitrate" to 128000))
            reject(measured().apply { put(key, value) }, AacJournalSchema.Reason.FORMAT_MISMATCH)
    }
    @Test fun `present non LC profile cannot be overridden by valid ASC`() {
        for (value in listOf(-1, 0, 1, 5, 29)) reject(measured().apply { put("aac-profile", value) }, AacJournalSchema.Reason.FORMAT_MISMATCH)
    }
    @Test fun `malformed present profile types reject including null`() {
        for (value in listOf(null, "2", 2L, 2.0, true)) {
            val fields = measured().apply { put("aac-profile", value) }
            reject(fields, AacJournalSchema.Reason.FORMAT_TYPE)
            assertThrows(AacJournalSchema.FormatFailure::class.java) { AacEncodedFormatFacts.profileMetadata(fields) }
        }
    }
    @Test fun `malformed required field types reject`() {
        for ((key, value) in listOf("mime" to 1, "sample-rate" to "48000", "channel-count" to 2L, "bitrate" to null, "csd-0" to "1190"))
            reject(measured().apply { put(key, value) }, AacJournalSchema.Reason.FORMAT_TYPE)
    }
    @Test fun `missing profile never permits malformed or alternate ASC`() {
        for (csd in listOf(byteArrayOf(), byteArrayOf(0x11), byteArrayOf(0x12, 0x10), byteArrayOf(0x11, 0x91.toByte()), byteArrayOf(0x11, 0x90.toByte(), 0)))
            reject(measured().apply { put("csd-0", csd) }, AacJournalSchema.Reason.CSD_MISMATCH)
    }
}
