package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class PhoneWiredCaptureTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun `wired endpoint without selection cannot claim legacy profile`() {
        val root = tmp.newFolder()
        val previous = root.resolve("probe012/link-1-ring/selected")
        assertTrue(previous.mkdirs())
        assertNull(HdmiCapture.claim(root, legacyPair = false))
        assertEquals(HdmiCapture.Selection(null), HdmiCapture.claim(root, wiredPair = true))
        assertFalse(previous.parentFile.resolve("claimed").exists())
        assertEquals(HdmiCapture.Profile.LINK, HdmiCapture.claim(root)?.capture?.profile)
    }

    @Test fun `malformed armed or spent markers block both profiles without changes`() {
        for (marker in listOf("selected", "claimed", "armed-1", "media-1")) {
            val root = tmp.newFolder()
            val previous = root.resolve("probe012/link-1-ring/selected")
            val wired = root.resolve("probe013/phone-wired-1")
            assertTrue(previous.mkdirs())
            assertTrue(wired.mkdirs())
            if (marker != "selected") assertTrue(wired.resolve("selected").mkdir())
            assertTrue(wired.resolve(marker).createNewFile())
            assertEquals(HdmiCapture.Selection(null), HdmiCapture.claim(root))
            assertFalse(previous.parentFile.resolve("claimed").exists())
            assertEquals(marker == "claimed", wired.resolve("claimed").exists())
        }
    }

    @Test fun `one fresh claim and arm available even with spent legacy markers`() {
        val root = tmp.newFolder()
        val previous = root.resolve("probe012/link-1/armed-1")
        assertTrue(previous.mkdirs())
        val wired = root.resolve("probe013/phone-wired-1")
        assertTrue(wired.resolve("selected").mkdirs())
        val pool = Executors.newFixedThreadPool(4)
        try {
            val capture = pool.invokeAll(List(8) { Callable { HdmiCapture.claim(root, wiredPair = true)?.capture } })
                .mapNotNull { it.get() }.single()
            assertEquals(HdmiCapture.Profile.PHONE_WIRED, capture.profile)
            assertNull(capture.reserve(1))
            assertTrue(wired.resolve("armed-1").mkdir())
            val round = pool.invokeAll(List(8) { Callable { capture.reserve(1) } }).mapNotNull { it.get() }.single()
            assertEquals(wired.resolve("media-1"), round.directory)
            assertEquals(round.directory, capture.directoryFor(1))
            assertFalse(capture.cancel(2))
            assertTrue(capture.cancel(1))
            assertNull(capture.directoryFor(1))
            assertNull(capture.reserve(2))
            assertEquals(HdmiCapture.Selection(null), HdmiCapture.claim(root))
            assertTrue(previous.isDirectory)
        } finally { pool.shutdownNow() }
    }

    @Test fun `terminal stops sampling without extending the absolute deadline`() {
        val start = 321L
        val budget = HdmiCapture.Profile.PHONE_WIRED.spanNs
        assertEquals(45_000_000_000L, budget)
        val window = TcpSampleWindow(start, budget)
        assertTrue(window.admit(start))
        window.stop()
        assertFalse(window.admit(start + 1_000_000_000L))
        assertTrue(window.contains(start + budget - 1))
        assertFalse(window.contains(start + budget))
    }
}
