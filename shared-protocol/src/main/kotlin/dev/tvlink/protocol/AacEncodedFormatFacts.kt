package dev.tvlink.protocol

/** Actual encoder output only. An absent profile is never synthesized into metadata. */
object AacEncodedFormatFacts {
    fun profileMetadata(fields: Map<String, Any?>): Int =
        if (fields.containsKey("aac-profile")) integer(fields, "aac-profile") else -1

    private fun fail(reason: AacJournalSchema.Reason): Nothing = throw AacJournalSchema.FormatFailure(reason)
    private fun integer(fields: Map<String, Any?>, key: String): Int =
        fields[key] as? Int ?: fail(AacJournalSchema.Reason.FORMAT_TYPE)

    fun verify(fields: Map<String, Any?>): ByteArray {
        for (key in listOf("mime", "sample-rate", "channel-count", "bitrate", "csd-0"))
            if (!fields.containsKey(key)) fail(AacJournalSchema.Reason.FORMAT_MISSING)
        val mime = fields["mime"] as? String ?: fail(AacJournalSchema.Reason.FORMAT_TYPE)
        if (mime != "audio/mp4a-latm" || integer(fields, "sample-rate") != AacFormat.RATE ||
            integer(fields, "channel-count") != AacFormat.CHANNELS || integer(fields, "bitrate") != AacFormat.BITRATE)
            fail(AacJournalSchema.Reason.FORMAT_MISMATCH)
        if (fields.containsKey("aac-profile") && integer(fields, "aac-profile") != 2)
            fail(AacJournalSchema.Reason.FORMAT_MISMATCH)
        val csd = fields["csd-0"] as? ByteArray ?: fail(AacJournalSchema.Reason.FORMAT_TYPE)
        // ASC 0x1190 is AAC-LC, 48 kHz, stereo, 1024 samples; accept no alternate ASC.
        if (!csd.contentEquals(byteArrayOf(0x11, 0x90.toByte()))) fail(AacJournalSchema.Reason.CSD_MISMATCH)
        return csd.copyOf()
    }
}
