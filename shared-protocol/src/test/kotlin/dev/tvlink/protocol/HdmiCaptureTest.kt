package dev.tvlink.protocol

import dev.tvlink.protocol.HdmiCapture.Profile.COMPARISON
import dev.tvlink.protocol.HdmiCapture.Profile.SUSTAINED
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class HdmiCaptureTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun `unarmed and ambiguous profiles do not consume any claim`() {
        val root = tmp.newFolder()
        assertNull(HdmiCapture.claim(root))
        for (profile in HdmiCapture.Profile.entries) {
            val dir = select(root, profile)
            assertFalse(dir.resolve("claimed").exists())
        }
        assertNotNull(HdmiCapture.claim(root))
        assertNull(HdmiCapture.claim(root)?.capture)
        assertTrue(HdmiCapture.Profile.entries.none { root.resolve("probe011/${it.nameOnDisk}/claimed").exists() })
    }

    @Test fun `comparison claims and reserves just once under concurrent entry`() {
        val root = tmp.newFolder()
        val dir = select(root, COMPARISON)
        val old = root.resolve("probe008/tv-1/timing.v1.bin")
        assertTrue(old.parentFile.mkdirs())
        old.writeText("historical")
        val pool = Executors.newFixedThreadPool(4)
        try {
            val claims = pool.invokeAll(List(8) { Callable { HdmiCapture.claim(root)?.capture } }).mapNotNull { it.get() }
            val capture = claims.single()
            assertNull(capture.reserve(1))
            assertTrue(dir.resolve("armed-1").mkdir())
            assertTrue(dir.resolve("armed-2").mkdir())
            val rounds = pool.invokeAll(List(8) { Callable { capture.reserve(1) } }).mapNotNull { it.get() }
            val round = rounds.single()
            assertEquals(dir.resolve("media-1"), capture.directoryFor(round.request))
            assertTrue(capture.cancel(1))
            assertNull(capture.reserve(2))
            assertFalse(dir.resolve("media-2").exists())
            assertNull(HdmiCapture.claim(root))
            assertEquals("historical", old.readText())
        } finally { pool.shutdownNow() }
    }

    @Test fun `sustained needs verified comparison and cannot skip the first arm`() {
        val root = tmp.newFolder()
        val dir = select(root, SUSTAINED)
        assertNull(HdmiCapture.claim(root)?.capture)
        approve(root, withCounts = false)
        assertNull(HdmiCapture.claim(root)?.capture)
        assertFalse(dir.resolve("claimed").exists())
        root.resolve("probe011/hdmi-comparison/media-1/counts.json").writeText("test fixture")
        val capture = checkNotNull(HdmiCapture.claim(root)?.capture)
        assertTrue(dir.resolve("armed-2").mkdir())
        assertNull(capture.reserve(1))
        assertFalse(dir.resolve("media-2").exists())
    }

    @Test fun `cancel preserves used path and stale request cannot cancel or acquire next round`() {
        val root = tmp.newFolder()
        approve(root)
        val dir = select(root, SUSTAINED)
        val capture = checkNotNull(HdmiCapture.claim(root)?.capture)
        for (slot in 1..3) assertTrue(dir.resolve("armed-$slot").mkdir())
        val first = checkNotNull(capture.reserve(10))
        val journal = first.directory.resolve("timing.v2.bin").apply { writeText("first") }
        assertNull(capture.reserve(11))
        assertFalse(capture.cancel(9))
        assertEquals(first.directory, capture.directoryFor(10))
        assertTrue(capture.cancel(10))
        assertNull(capture.directoryFor(10))
        assertNull(capture.reserve(10))
        val second = checkNotNull(capture.reserve(11))
        assertEquals(dir.resolve("media-2"), second.directory)
        assertFalse(capture.cancel(10))
        assertNull(capture.directoryFor(10))
        assertEquals(second.directory, capture.directoryFor(11))
        assertTrue(capture.cancel(11))
        assertNull(capture.reserve(12))
        assertEquals("first", journal.readText())
        assertFalse(second.directory.resolve(journal.name).exists())
    }

    @Test fun `existing path is never opened or overwritten`() {
        val root = tmp.newFolder()
        val dir = select(root, COMPARISON)
        val capture = checkNotNull(HdmiCapture.claim(root)?.capture)
        assertTrue(dir.resolve("armed-1").mkdir())
        val old = tmp.newFolder()
        val journal = old.resolve("timing.v2.bin").apply { writeText("original") }
        Files.createSymbolicLink(dir.resolve("media-1").toPath(), old.toPath())
        assertNull(capture.reserve(1))
        assertNull(capture.directoryFor(1))
        assertEquals("original", journal.readText())
    }

    @Test fun `each profile has its exact half open window and stops sampling on cancel`() {
        for ((profile, span) in listOf(COMPARISON to 45_000_000_000L, SUSTAINED to 88_000_000_000L)) {
            assertEquals(span, profile.spanNs)
            val start = Long.MAX_VALUE - 100L
            val window = TcpSampleWindow(start, profile.spanNs)
            assertFalse(window.contains(start - 1))
            assertTrue(window.admit(start))
            assertFalse(window.admit(start.plus(99_999_999)))
            assertTrue(window.admit(start.plus(100_000_000)))
            assertTrue(window.admit(start.plus(span - 1)))
            assertFalse(window.contains(start.plus(span)))
            assertFalse(window.admit(start.plus(span)))
            val cancelled = TcpSampleWindow(start, span)
            cancelled.stop()
            assertFalse(cancelled.admit(start))
        }
    }

    private fun select(root: File, profile: HdmiCapture.Profile): File =
        root.resolve("probe011/${profile.nameOnDisk}").also { assertTrue(it.resolve("selected").mkdirs()) }

    private fun approve(root: File, withCounts: Boolean = true) {
        assertTrue(root.resolve("probe011/comparison-ok").mkdirs())
        val media = root.resolve("probe011/hdmi-comparison/media-1")
        assertTrue(media.mkdirs())
        if (withCounts) media.resolve("counts.json").writeText("test fixture")
    }
}
