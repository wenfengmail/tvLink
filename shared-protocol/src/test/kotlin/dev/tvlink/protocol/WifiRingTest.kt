package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test

class WifiRingTest {
    private val start = "mWifiUsabilityStatsEntriesRingBuffer:"
    private val end = "mWifiUsabilityStatsTrainingExamples:"

    @Test fun `only live ring numbers survive and missing fields stay missing`() {
        val privateValue = "some-private-network-example"
        val same = "timestamp_ms=53951134,rssi=-44,link_speed_mbps=1200,total_tx_success=206," +
            "total_tx_retries=12,SSID=$privateValue,BSSID=01:23:45:67:89:ab,is_same_bssid_and_freq=true,link_id=0,rssi=-51"
        val rows = checkNotNull(WifiRing.read(sequenceOf(same, start, same,
            "timestamp_ms=53954155,is_same_bssid_and_freq=false,total_tx_bad=0", end, same)))
        assertEquals(2, rows.size)
        assertEquals(WifiRing.fields.toSet(), rows[0].keys)
        assertEquals(-44L, rows[0]["rssi"])
        assertEquals(1L, rows[0]["is_same_bssid_and_freq"])
        assertEquals(0L, rows[1]["is_same_bssid_and_freq"])
        assertEquals(0L, rows[1]["total_tx_bad"])
        assertNull(rows[0]["total_tx_bad"])
        assertFalse(rows.toString().contains(privateValue))
        assertFalse(rows.toString().contains("01:23:45:67:89:ab"))
    }

    @Test fun `missing footer or ambiguous or excessive sample is unusable`() {
        assertNull(WifiRing.read(sequenceOf(start, "timestamp_ms=2")))
        assertNull(WifiRing.read(sequenceOf(start, "timestamp_ms=2,total_tx_retries=1,total_tx_retries=2", end)))
        assertNull(WifiRing.read(sequenceOf(start, "timestamp_ms=0", end)))
        assertNull(WifiRing.read(sequenceOf(start, "timestamp_ms=2," + "a".repeat(65536), end)))
        assertNull(WifiRing.read(sequenceOf(start) + generateSequence(1) { it + 1 }.take(257).map { "timestamp_ms=$it" } + end))
    }

    @Test fun `partial tokens cannot masquerade as valid numeric fields`() {
        val row = checkNotNull(WifiRing.read(sequenceOf(start,
            "timestamp_ms=2,total_tx_retries=1.5,rssi=-44x,link_speed_mbps=9999999999999999999", end))).single()
        assertNull(row["total_tx_retries"])
        assertNull(row["rssi"])
        assertNull(row["link_speed_mbps"])
    }
}
