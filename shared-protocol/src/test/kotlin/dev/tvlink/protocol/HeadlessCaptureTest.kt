package dev.tvlink.protocol

import dev.tvlink.protocol.ProbeEvidence.HeadlessCapture
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors

@RunWith(Parameterized::class)
class HeadlessCaptureTest(private val profile: HeadlessCapture, private val slot: Int) {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun `one reserved round and reentry does not touch historical budgets`() {
        val root = tmp.newFolder()
        for (path in listOf("probe005/lan-1", "probe006/armed", "probe006/media-1", "probe007/comparison/selected",
            "probe007/comparison/claimed", "probe007/comparison/media-1", "probe007/sustained/selected")) {
            assertTrue(root.resolve(path).mkdirs())
        }
        root.resolve("probe006/capability.jsonl").writeText("existing evidence")
        fun oldState() = root.walkTopDown().filter { it.relativeTo(root).path.startsWith("probe00") &&
            !it.relativeTo(root).path.startsWith("probe009") }.associate { it.relativeTo(root).path to
            if (it.isDirectory) null else it.readText() }
        val before = oldState()
        val base = root.resolve(profile.directory)
        assertNull(ProbeEvidence.selectHeadless(root))
        assertTrue(base.resolve("selected").mkdirs())
        assertNull(ProbeEvidence.reserveHeadlessMedia(root, profile))
        if (profile == HeadlessCapture.POSTFIX) {
            base.resolve("fix-id").writeText(FIX)
            assertNull(ProbeEvidence.selectHeadless(root, FIX)?.capture)
            val first = root.resolve("probe009/headless-1/media-1/counts.json")
            assertTrue(first.parentFile.mkdirs())
            first.writeText("{}")
            assertNull(ProbeEvidence.selectHeadless(root)?.capture)
            assertNull(ProbeEvidence.selectHeadless(root, "wrong-fix")?.capture)
        }
        assertEquals(profile, ProbeEvidence.selectHeadless(root, FIX)?.capture)
        assertNull(ProbeEvidence.selectHeadless(root, FIX))
        assertNull(ProbeEvidence.reserveHeadlessMedia(root, profile))
        assertTrue(base.resolve("armed-1").mkdir())
        val pool = Executors.newFixedThreadPool(4)
        try {
            val claimed = pool.invokeAll(List(8) { Callable { ProbeEvidence.reserveHeadlessMedia(root, profile) } })
                .mapNotNull { it.get() }
            assertEquals(1, claimed.size)
            claimed.forEach { it.finish(); assertTrue(it.await(2_000)) }
        } finally { pool.shutdownNow() }
        assertNull(ProbeEvidence.reserveHeadlessMedia(root, profile))
        assertFalse(File(base, "media-2").exists())
        assertEquals(before, oldState())
    }

    @Test fun `ambiguous selection does not claim either profile`() {
        val root = tmp.newFolder()
        HeadlessCapture.entries.forEach { assertTrue(root.resolve("${it.directory}/selected").mkdirs()) }
        assertNotNull(ProbeEvidence.selectHeadless(root, FIX))
        assertNull(ProbeEvidence.selectHeadless(root, FIX)?.capture)
        assertFalse(root.resolve("${profile.directory}/claimed").exists())
    }

    @Test fun `both profiles have distinct timing slots and one exclusive 45 second window`() {
        assertEquals(slot, profile.timingSlot)
        assertEquals(45_000_000_000L, profile.spanNs)
        val start = 90L
        val window = TcpSampleWindow(start, profile.spanNs)
        assertFalse(window.contains(start - 1))
        assertTrue(window.contains(start))
        assertTrue(window.contains(start + profile.spanNs - 1))
        assertFalse(window.contains(start + profile.spanNs))
        assertTrue(window.admit(start))
        assertFalse(window.admit(start + 99_999_999))
        assertFalse(window.admit(start + profile.spanNs))
        assertTrue(window.admit(start + profile.spanNs - 1))
        val early = TcpSampleWindow(start, profile.spanNs)
        early.stop()
        assertFalse(early.admit(start + 100_000_000))
    }

    companion object {
        private const val FIX = "reviewed-fix"
        @JvmStatic @Parameterized.Parameters(name = "{0}") fun profiles(): List<Array<Any>> =
            listOf(arrayOf(HeadlessCapture.INITIAL, 1), arrayOf(HeadlessCapture.POSTFIX, 2))
    }
}
