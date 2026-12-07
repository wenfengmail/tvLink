package dev.tvlink.protocol

import dev.tvlink.protocol.ProbeEvidence.WiredCapture
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WiredCaptureTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun finish(evidence: ProbeEvidence?) = requireNotNull(evidence).let {
        it.finish()
        assertTrue(it.await(2_000))
    }

    @Test fun `wired comparison is explicit one shot and does not touch old budgets`() {
        val root = tmp.newFolder()
        for (slot in 1..2) finish(ProbeEvidence.reserve(root, ProbeEvidence.Lane.LAN))
        assertTrue(root.resolve("probe006/armed").mkdirs())
        finish(ProbeEvidence.reserveTcpMedia(root))
        val before = root.walkTopDown().filter(File::isFile).associate { it to it.readText() }
        val mode = WiredCapture.COMPARISON
        val base = root.resolve(mode.directory)
        assertNull(ProbeEvidence.claimWiredCapture(root))
        assertNull(ProbeEvidence.reserveWiredMedia(root, mode))
        assertTrue(base.resolve("selected").mkdirs())
        assertEquals(mode, ProbeEvidence.claimWiredCapture(root))
        assertNull(ProbeEvidence.claimWiredCapture(root))
        assertNull(ProbeEvidence.reserveWiredMedia(root, mode))
        assertTrue(base.resolve("armed-1").mkdir())
        finish(ProbeEvidence.reserveWiredMedia(root, mode))
        assertTrue(base.resolve("armed-2").mkdir())
        assertNull(ProbeEvidence.reserveWiredMedia(root, mode))
        assertTrue(base.resolve("media-1/counts.json").isFile)
        assertFalse(base.resolve("media-2").exists())
        assertNull(ProbeEvidence.reserveTcpMedia(root))
        assertNull(ProbeEvidence.reserve(root, ProbeEvidence.Lane.LAN))
        assertEquals(before, before.keys.associateWith { it.readText() })
    }

    @Test fun `sustained slots cannot skip the first round or replenish after selection`() {
        val root = tmp.newFolder()
        val mode = WiredCapture.SUSTAINED
        val base = root.resolve(mode.directory)
        assertTrue(root.resolve("probe007/comparison/selected").mkdirs())
        assertEquals(WiredCapture.COMPARISON, ProbeEvidence.claimWiredCapture(root))
        assertTrue(base.resolve("selected").mkdirs())
        assertTrue(base.resolve("armed-2").mkdir())
        assertEquals(mode, ProbeEvidence.claimWiredCapture(root))
        assertNull(ProbeEvidence.reserveWiredMedia(root, mode))
        assertTrue(base.resolve("armed-1").mkdir())
        repeat(2) { finish(ProbeEvidence.reserveWiredMedia(root, mode)) }
        assertTrue(base.resolve("media-2/counts.json").isFile)
        assertNull(ProbeEvidence.claimWiredCapture(root))
        assertNull(ProbeEvidence.reserveWiredMedia(root, mode))
    }

    @Test fun `both windows preserve cadence and the sustained window crosses 65 seconds`() {
        val start = 7L
        assertEquals(45_000_000_000L, WiredCapture.COMPARISON.spanNs)
        assertEquals(88_000_000_000L, WiredCapture.SUSTAINED.spanNs)
        for (mode in WiredCapture.entries) {
            val window = TcpSampleWindow(start, mode.spanNs)
            assertTrue(window.admit(start))
            assertFalse(window.admit(start + TcpSampleWindow.PERIOD_NS - 1))
            assertFalse(window.admit(start + mode.spanNs))
            assertTrue(window.admit(start + mode.spanNs - 1))
        }
        assertTrue(TcpSampleWindow(start, WiredCapture.SUSTAINED.spanNs).admit(start + 65_000_000_000L))
    }
}
