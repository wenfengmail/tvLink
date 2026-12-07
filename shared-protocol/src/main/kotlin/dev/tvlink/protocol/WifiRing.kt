package dev.tvlink.protocol

/** Only the numeric allowlist from WifiMetrics' live ring, not training examples or other dumps. */
object WifiRing {
    private const val START = "mWifiUsabilityStatsEntriesRingBuffer"
    private const val END = "mWifiUsabilityStatsTrainingExamples"
    private const val MAX_ROWS = 256
    private const val MAX_LINE = 64 * 1024
    private const val MAX_DUMP = 16 * 1024 * 1024
    val fields = listOf("timestamp_ms", "seq_num_inside_framework", "total_tx_success", "total_tx_retries",
        "total_tx_bad", "total_rx_success", "total_cca_busy_freq_time_ms", "total_radio_on_freq_time_ms",
        "rssi", "link_speed_mbps", "is_same_bssid_and_freq")
    // The per-link section also contains rssi; only the scalar adjacent to the timestamp is unambiguous.
    private val rootRssi = Regex("^timestamp_ms=[0-9]{1,19},\\s*rssi=(-?[0-9]{1,19})(?=,|\\s*$)")
    private val assignment = Regex("(?:^|,)\\s*(${fields.filterNot { it == "rssi" }.joinToString("|")})=(-?[0-9]{1,19}|true|false)(?=,|\\s*$)")

    fun read(lines: Sequence<String>): List<Map<String, Long?>>? {
        var inRing = false
        var scanned = 0L
        val rows = ArrayList<Map<String, Long?>>()
        for (line in lines) {
            scanned += line.length + 1L
            if (scanned > MAX_DUMP) return null
            if (line.length < 100) {
                when (line.trim().substringBefore(':')) {
                    START -> {
                        if (inRing) return null
                        inRing = true
                        continue
                    }
                    END -> if (inRing) return rows
                }
            }
            if (!inRing || line.isBlank()) continue
            if (!line.startsWith("timestamp_ms=") || line.length > MAX_LINE || rows.size == MAX_ROWS) return null
            val numbers = linkedMapOf<String, Long?>()
            numbers["rssi"] = rootRssi.find(line)?.groupValues?.get(1)?.toLongOrNull()
            for (entry in assignment.findAll(line)) {
                val (field, value) = entry.destructured
                if (numbers.containsKey(field)) return null
                numbers[field] = if (field == "is_same_bssid_and_freq") when (value) {
                    "true" -> 1L
                    "false" -> 0L
                    else -> null
                } else value.toLongOrNull()
            }
            if ((numbers["timestamp_ms"] ?: 0) <= 0) return null
            rows.add(fields.associateWith(numbers::get))
        }
        return null // Missing footer or interrupted read; don't use a partial window.
    }
}
