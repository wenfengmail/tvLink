package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProbeEvidenceTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun `bounded disk ring preserves final evidence and counts eviction BitsUT`() {
        val directory = files.newFolder()
        val recorder = ProbeEvidence.forTest(directory, 900, 128)
        for (id in 1L..20L) assertTrue(recorder.record(ProbeEvidence.Metric(ProbeEvidence.Phase.RX, id, 16_667)))
        recorder.finish()
        assertFalse(recorder.record(ProbeEvidence.Metric(ProbeEvidence.Phase.RX, 21)))
        assertTrue(recorder.await(2_000))
        val parts = directory.listFiles()!!.filter { it.extension == "jsonl" }
        assertEquals(2, parts.size)
        assertTrue(parts.all { it.length() <= 900 })
        val rows = parts.flatMap { it.readLines() }
        assertTrue(rows.size in 2..5)
        assertTrue(rows.any { it.contains("\"frame\":20,") })
        assertFalse(rows.any { it.contains("\"frame\":1,") })
        val counts = directory.resolve("counts.json").readText()
        assertTrue(counts.contains("\"queue_dropped\":0"))
        assertTrue(counts.contains("\"evicted\":${20 - rows.size},"))
        assertTrue(counts.contains("\"io_error\":false"))
    }

    @Test fun `session records retain startup evidence at the disk cap BitsUT`() {
        val directory = files.newFolder()
        val recorder = ProbeEvidence.forTest(directory, 900, 128, preserveFirstChunks = true)
        for (id in 1L..20L) assertTrue(recorder.record(ProbeEvidence.Metric(ProbeEvidence.Phase.ENCODER, id)))
        recorder.finish()
        assertTrue(recorder.await(2_000))
        val rows = directory.listFiles()!!.filter { it.extension == "jsonl" }.flatMap { it.readLines() }
        assertTrue(rows.any { it.contains("\"frame\":1,") })
        assertFalse(rows.any { it.contains("\"frame\":20,") })
        val counts = directory.resolve("counts.json").readText()
        assertTrue(counts.contains("\"evicted\":0"))
        assertTrue(counts.contains("\"capped\":${20 - rows.size}"))
    }

    @Test fun `metric schema contains only fixed numeric and enum fields BitsUT`() {
        val json = ProbeEvidence.Metric(ProbeEvidence.Phase.WALL_RETURN_TX, 9, outcome = ProbeEvidence.Outcome.CLOSED).json(2, 42)
        val keys = Regex("\"([a-z_]+)\":").findAll(json).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("seq", "clock_ns", "phase", "frame", "bytes", "pts_us", "duration_ns", "queue", "outcome",
            "wait_ns", "pack_ns", "crypto_ns", "io_ns", "flush_ns", "copy_ns", "check_ns", "record_ns", "gc_count", "heap", "thermal", "codec"), keys)
        assertTrue(json.contains("\"outcome\":\"CLOSED\""))
        assertTrue(json.endsWith("}\n"))
    }

    @Test fun `end of reservation does not replenish two round budget BitsUT`() {
        val root = files.newFolder()
        repeat(2) {
            val item = requireNotNull(ProbeEvidence.reserve(root, ProbeEvidence.Lane.LAN))
            item.finish()
            assertTrue(item.await(2_000))
        }
        assertNull(ProbeEvidence.reserve(root, ProbeEvidence.Lane.LAN))
    }
}
