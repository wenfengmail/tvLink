package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class LinkCaptureTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun `35 second half open budget independent of older profiles`() {
        val profile = HdmiCapture.Profile.LINK
        assertEquals(1, profile.rounds)
        assertEquals(35_000_000_000L, profile.spanNs)
        val now = 1_000_000L
        val window = TcpSampleWindow(now, profile.spanNs)
        assertTrue(window.contains(now + profile.spanNs - 1))
        assertFalse(window.contains(now + profile.spanNs))
        assertEquals(45_000_000_000L, HdmiCapture.Profile.COMPARISON.spanNs)
        assertEquals(88_000_000_000L, HdmiCapture.Profile.SUSTAINED.spanNs)
    }

    @Test fun `initial preflight with a spent or armed budget cannot be replaced`() {
        val root = tmp.newFolder()
        assertTrue(root.resolve("probe012/link-1/armed-1").mkdirs())
        val retry = root.resolve("probe012/${HdmiCapture.Profile.LINK.nameOnDisk}")
        assertTrue(retry.resolve("selected").mkdirs())
        assertNotNull(HdmiCapture.claim(root))
        assertNull(HdmiCapture.claim(root)?.capture)
        assertFalse(retry.resolve("claimed").exists())
    }

    @Test fun `claim and reserve once even after cancel or reconnect without touching old quota`() {
        val root = tmp.newFolder()
        val legacy = root.resolve("probe011/hdmi-comparison")
        assertTrue(legacy.resolve("selected").mkdirs())
        val rejected = root.resolve("probe012/link-1")
        assertTrue(rejected.resolve("selected").mkdirs())
        assertTrue(rejected.resolve("claimed").mkdirs())
        val link = root.resolve("probe012/${HdmiCapture.Profile.LINK.nameOnDisk}")
        assertTrue(link.resolve("selected").mkdirs())
        val workers = Executors.newFixedThreadPool(4)
        try {
            val claimed = workers.invokeAll(List(8) { Callable { HdmiCapture.claim(root)?.capture } })
                .mapNotNull { it.get() }.single()
            assertEquals(link, claimed.directory)
            assertNull(claimed.reserve(1))
            assertTrue(link.resolve("armed-1").mkdir())
            val slots = workers.invokeAll(List(8) { Callable { claimed.reserve(1) } }).mapNotNull { it.get() }
            assertEquals(link.resolve("media-1"), slots.single().directory)
            assertTrue(claimed.cancel(1))
            assertNull(claimed.reserve(2))
            assertNotNull(HdmiCapture.claim(root))
            assertNull(HdmiCapture.claim(root)?.capture)
            assertFalse(legacy.resolve("claimed").exists())
        } finally { workers.shutdownNow() }
    }
}
