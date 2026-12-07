package dev.tvlink.receiver

/** One vendor parameter candidate; configure success or format echo does not prove support. */
internal object DecoderLowLatency {
    const val CODEC = "OMX.amlogic.avc.decoder.awesome"
    const val KEY = "vendor.low-latency.enable"

    fun parameters(codec: String, api: Int): Map<String, Int> =
        if (codec == CODEC && api == 28) mapOf(KEY to 1) else emptyMap()

    // Called once after successful configure on the original owner. Diagnostic errors do not
    // replace configure failures; missing, unreadable, and numeric values remain distinct.
    fun observe(inputFormat: () -> (String) -> Int?): String {
        val read = try { inputFormat() } catch (_: Exception) { null }
        fun number(key: String): String {
            if (read == null) return "present=-1 value=0 readable=0"
            return try {
                val value = read(key)
                if (value == null) "present=0 value=0 readable=1"
                else "present=1 value=$value readable=1"
            } catch (_: Exception) { "present=-1 value=0 readable=0" }
        }
        return "decoder_input_config codec=$CODEC candidate=1 requested=1 configureSucceeded=1 " +
            "inputFormatReported=${if (read == null) 0 else 1} " +
            "vendor(${number(KEY)}) lowLatency(${number("low-latency")}) " +
            "width(${number("width")}) height(${number("height")}) supportVerified=0 benefitVerified=0"
    }
}
