package dev.tvlink.protocol

import dev.tvlink.protocol.TcpInfo.Field
import dev.tvlink.protocol.TcpInfo.QueueField
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

class TcpInfoTest {
    @Test fun `SACK and OOO exact optlen boundary native unsigned and absent versus zero`() {
        for (order in listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
            for (value in listOf(0, Int.MAX_VALUE, Int.MIN_VALUE, -1)) {
                val raw = ByteBuffer.allocate(256).order(order).putInt(28, value).putInt(224, value).array()
                for ((field, end) in listOf(Field.SACKED to 32, Field.RCV_OOOPACK to 228)) {
                    assertFalse(field in TcpInfo.parse(raw, end - 1, order))
                    assertEquals(value.toUInt().toULong(), TcpInfo.parse(raw, end, order)[field])
                }
                assertEquals(value.toUInt().toULong(), TcpInfo.parse(raw, 168, order)[Field.SACKED])
                assertFalse(Field.RCV_OOOPACK in TcpInfo.parse(raw, 168, order))
                assertEquals(value.toUInt().toULong(), TcpInfo.parse(raw, 232, order)[Field.RCV_OOOPACK])
            }
        }
    }

    @Test fun `SACK gauge never delta and OOO counter rejects reset missing or socket change`() {
        assertFalse(Field.SACKED.counter)
        for ((a, b) in listOf(0uL to 0uL, 1uL to 9uL, 9uL to 1uL))
            assertNull(TcpInfo.delta(Field.SACKED, a, b, true))
        assertTrue(Field.RCV_OOOPACK.counter)
        assertEquals(1uL, TcpInfo.delta(Field.RCV_OOOPACK, 4294967294uL, 4294967295uL, true))
        assertEquals(0uL, TcpInfo.delta(Field.RCV_OOOPACK, 0uL, 0uL, true))
        assertNull(TcpInfo.delta(Field.RCV_OOOPACK, 4294967295uL, 0uL, true))
        assertNull(TcpInfo.delta(Field.RCV_OOOPACK, 0uL, 1uL, false))
        assertNull(TcpInfo.delta(Field.RCV_OOOPACK, null, 1uL, true))
        assertNull(TcpInfo.delta(Field.RCV_OOOPACK, 1uL, null, true))
    }

    @Test fun `new diagnostics are optional and legacy JSON entries remain exact`() {
        val fields = TcpInfo.parse(ByteArray(232).apply { this[0] = 1 }, 232, ByteOrder.LITTLE_ENDIAN)
        val old = fields - Field.SACKED - Field.RCV_OOOPACK
        val queues = mapOf(QueueField.SEND_Q to 0, QueueField.RECV_Q to 0)
        val reading = TcpInfo.Reading(232, old, queues)
        assertTrue(reading.usable(true)); assertTrue(reading.usable(false))
        assertEquals(reading.json(), reading.copy(fields = fields).json()
            .replace(",\"sacked\":0", "").replace(",\"rcv_ooopack\":0", ""))
    }

    @Test fun `parse excludes partial fields and keeps supported zero values`() {
        val bytes = ByteArray(256).apply { this[0] = 1 }
        fun parse(length: Int) = TcpInfo.parse(bytes, length, ByteOrder.LITTLE_ENDIAN)
        assertTrue(parse(0).isEmpty())
        assertEquals(mapOf(Field.STATE to 1uL), parse(1))
        assertFalse(Field.TOTAL_RETRANS in parse(103))
        assertEquals(0uL, parse(104)[Field.TOTAL_RETRANS])
        assertFalse(Field.BYTES_ACKED in parse(127))
        assertEquals(0uL, parse(128)[Field.BYTES_ACKED])
        assertFalse(Field.NOTSENT_BYTES in parse(147))
        assertEquals(0uL, parse(148)[Field.NOTSENT_BYTES])
        assertFalse(Field.BYTES_RETRANS in parse(212))
        assertEquals(0uL, parse(216)[Field.BYTES_RETRANS])
        assertFalse(Field.SND_WND in parse(231))
        assertEquals(0uL, parse(232)[Field.SND_WND])
        assertEquals(Field.entries.toSet(), parse(256).keys)
        assertThrows(IllegalArgumentException::class.java) { parse(-1) }
        assertThrows(IllegalArgumentException::class.java) { parse(257) }
    }

    @Test fun `parse honors native order and unsigned field sizes`() {
        for (order in listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
            val bytes = ByteBuffer.allocate(232).order(order).apply {
                put(2, 0xFE.toByte()); putInt(68, 0xFEDCBA98.toInt()); putLong(120, -1L); putInt(228, 65536)
            }.array()
            val fields = TcpInfo.parse(bytes, bytes.size, order)
            assertEquals(254uL, fields[Field.RETRANSMITS])
            assertEquals(0xFEDCBA98uL, fields[Field.RTT_US])
            assertEquals(ULong.MAX_VALUE, fields[Field.BYTES_ACKED])
            assertEquals(65536uL, fields[Field.SND_WND])
        }
    }

    @Test fun `counter deltas distinguish unchanged from reset and a different socket`() {
        val counter = Field.TOTAL_RETRANS
        assertEquals(11uL, TcpInfo.delta(counter, 1uL, 12uL, true))
        assertEquals(0uL, TcpInfo.delta(counter, 0uL, 0uL, true))
        assertNull(TcpInfo.delta(counter, 12uL, 0uL, true))
        assertNull(TcpInfo.delta(counter, 0uL, 12uL, false))
        assertNull(TcpInfo.delta(counter, null, 12uL, true))
        assertNull(TcpInfo.delta(counter, 12uL, null, true))
        assertNull(TcpInfo.delta(Field.SND_CWND, 1uL, 12uL, true))
    }

    @Test fun `capability gate is directional and does not treat errno as a queue metric`() {
        val full = TcpInfo.parse(ByteArray(232).apply { this[0] = 1 }, 232, ByteOrder.LITTLE_ENDIAN)
        val queues = mapOf(QueueField.SEND_Q to 0, QueueField.RECV_Q to 0, QueueField.OUTQ_NSD to -13)
        val reading = TcpInfo.Reading(232, full, queues)
        assertTrue(reading.usable(sender = true))
        assertTrue(reading.usable(sender = false))
        assertFalse(reading.copy(fields = full - Field.SND_WND).usable(sender = true))
        assertFalse(reading.copy(fields = full - Field.NOTSENT_BYTES).usable(sender = true))
        assertTrue(reading.copy(fields = full - Field.NOTSENT_BYTES, queues = queues + (QueueField.OUTQ_NSD to 0)).usable(sender = true))
        assertFalse(reading.copy(queues = queues - QueueField.SEND_Q).usable(sender = true))
        assertFalse(reading.copy(queues = queues + (QueueField.RECV_Q to -13)).usable(sender = false))
        assertFalse(reading.copy(fields = full + (Field.STATE to 7uL)).usable(sender = true))
    }

    @Test fun `window bounds cadence and stops instead of catching up`() {
        val start = 50L
        val window = TcpSampleWindow(start)
        assertFalse(window.admit(start - 1))
        assertTrue(window.admit(start))
        assertFalse(window.admit(start + TcpSampleWindow.PERIOD_NS - 1))
        assertTrue(window.admit(start + TcpSampleWindow.PERIOD_NS))
        assertTrue(window.admit(start + TcpSampleWindow.SPAN_NS - 1))
        assertFalse(window.admit(start + TcpSampleWindow.SPAN_NS))
        val stopped = TcpSampleWindow(start)
        stopped.stop()
        assertFalse(stopped.admit(start))
    }

    @Test fun `visible window accepts the measured R4 bracket and full public budget`() {
        val start = 456L
        val cap = PublicClock.BUDGET_MS * 1_000_000L
        for (span in listOf(1L, 44_999_999_999L, 90_000_000_001L, 101_996_000_000L, 104_541_000_000L,
                            107_547_000_000L, cap)) {
            val window = TcpSampleWindow.forVisible(start, span)
            assertEquals(span, window.spanNs)
            assertFalse(window.contains(start - 1))
            assertTrue(window.admit(start))
            assertTrue(window.contains(start + span - 1))
            assertFalse(window.admit(start + span))
        }
        for (span in listOf(-1L, 0L, cap + 1, Long.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { TcpSampleWindow.forVisible(start, span) }
        }
    }

    @Test fun `legacy window retains both bounds and the exact LINK exception`() {
        val link = HdmiCapture.Profile.LINK.spanNs
        val lower = 45_000_000_000L
        val upper = 90_000_000_000L
        for (span in listOf(lower, upper, link)) assertEquals(span, TcpSampleWindow(1, span).spanNs)
        for (span in listOf(lower - 1, upper + 1, link - 1, link + 1, 120_000_000_000L)) {
            assertThrows(IllegalArgumentException::class.java) { TcpSampleWindow(1, span) }
        }
    }

    @Test fun `failed visible window construction seals the real writer and preserves its media marker`() {
        val root = Files.createTempDirectory("visible-failed-start").toFile()
        try {
            val slot = root.resolve("media-1").apply { check(mkdir()) }
            val evidence = ProbeEvidence.openVisibleMedia(slot)
            try {
                assertThrows(IllegalArgumentException::class.java) { evidence.visibleTcpWindow(1, 0) }
                assertTrue("Writer must exit without another finish call", evidence.await(2_000))
                assertFalse(evidence.record(ProbeEvidence.Metric(ProbeEvidence.Phase.BEGIN, 1)))
                assertFalse(slot.mkdir())
                assertEquals(setOf("counts.json"), slot.list()!!.toSet())
                assertEquals("{\"offered\":0,\"queue_dropped\":0,\"written\":0,\"evicted\":0,\"last_chunk\":-1,\"io_error\":false}\n",
                    slot.resolve("counts.json").readText())
            } finally { evidence.finish() }
        } finally { root.deleteRecursively() }
    }

    @Test fun `armed media reservation is one shot and independent of exhausted LAN quota`() {
        val root = Files.createTempDirectory("tcp-evidence").toFile()
        try {
            repeat(2) {
                val lane = requireNotNull(ProbeEvidence.reserve(root, ProbeEvidence.Lane.LAN))
                lane.finish()
                assertTrue(lane.await(2_000))
            }
            assertNull(ProbeEvidence.reserveTcpMedia(root))
            assertTrue(root.resolve("probe006/armed").mkdirs())
            val media = requireNotNull(ProbeEvidence.reserveTcpMedia(root))
            val row = TcpSample(1, 13, 20, 28, TcpInfo.Reading(1, mapOf(Field.STATE to 1uL), mapOf(QueueField.RECV_Q to 0)))
            assertTrue(media.recordTcp(row))
            media.finish()
            assertTrue(media.await(2_000))
            assertEquals("{\"schema\":1,\"phase\":\"TCP\",\"seq\":1,\"request\":1,\"clock_ns\":13,\"end_ns\":20,\"api\":28,\"optlen\":1,\"state\":1,\"recv_q\":0}\n",
                root.resolve("probe006/media-1/0.jsonl").readText())
            assertFalse(media.recordTcp(row))
            assertNull(ProbeEvidence.reserveTcpMedia(root))
            assertNull(ProbeEvidence.reserve(root, ProbeEvidence.Lane.LAN))
        } finally { root.deleteRecursively() }
    }
}
