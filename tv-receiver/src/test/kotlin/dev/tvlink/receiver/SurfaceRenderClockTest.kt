package dev.tvlink.receiver

import org.junit.Assert.*
import org.junit.Test

class SurfaceRenderClockTest {
    private class Releases {
        val timed = mutableListOf<Pair<Int, Long>>()
        val boolean = mutableListOf<Pair<Int, Boolean>>()
        fun release(index: Int, timestampNs: Long) { timed.add(index to timestampNs) }
        fun release(index: Int, render: Boolean) { boolean.add(index to render) }
    }

    @Test fun `use true selects timestamp overload and reads local clock exactly once BitsUT`() {
        val calls = Releases()
        var clockReads = 0
        val tvNow = 8_765_432_109L
        releaseSurfaceOutput(7, true, { clockReads++; tvNow }, calls::release, calls::release)
        assertEquals(1, clockReads)
        assertEquals(listOf(7 to tvNow), calls.timed)
        assertTrue(calls.boolean.isEmpty())
    }

    @Test fun `use false keeps boolean false without reading clock BitsUT`() {
        val calls = Releases()
        releaseSurfaceOutput(4, false, { error("clock must not be read") }, calls::release, calls::release)
        assertEquals(listOf(4 to false), calls.boolean)
        assertTrue(calls.timed.isEmpty())
    }

    @Test fun `each rendered output reads fresh local now without source PTS conversion BitsUT`() {
        val calls = Releases()
        val sourcePts = 22_000_000_000L
        val now = ArrayDeque(listOf(123_456_000L, 123_457_000L))
        val map = DecoderPts(15, 2)
        map.queued(91, sourcePts)
        releaseSurfaceOutput(1, true, { now.removeFirst() }, calls::release, calls::release)
        releaseSurfaceOutput(2, true, { now.removeFirst() }, calls::release, calls::release)
        assertEquals(listOf(1 to 123_456_000L, 2 to 123_457_000L), calls.timed)
        assertTrue(now.isEmpty())
        assertEquals(91L, map.find(15, sourcePts, rendered = true))
        assertEquals(1L, map.renderedCount(91))
        assertEquals(DecoderPts.MISSING, map.find(15, 123_456L))
    }

    @Test fun `clock exception propagates without release or fallback BitsUT`() {
        val calls = Releases()
        val failure = IllegalStateException("clock failure")
        try {
            releaseSurfaceOutput(5, true, { throw failure }, calls::release, calls::release)
            fail("must propagate")
        } catch (e: IllegalStateException) { assertSame(failure, e) }
        assertTrue(calls.timed.isEmpty())
        assertTrue(calls.boolean.isEmpty())
    }

    @Test fun `timestamp release exception propagates without boolean retry BitsUT`() {
        val calls = Releases()
        val failure = IllegalStateException("codec failure")
        var clockReads = 0
        try {
            releaseSurfaceOutput(5, true, { clockReads++; 99L }, { index, ns ->
                assertEquals(5, index); assertEquals(99L, ns); throw failure
            }, calls::release)
            fail("must propagate")
        } catch (e: IllegalStateException) { assertSame(failure, e) }
        assertEquals(1, clockReads)
        assertTrue(calls.boolean.isEmpty())
    }

    @Test fun `discard exception propagates without reading clock BitsUT`() {
        val failure = IllegalStateException("discard failure")
        try {
            releaseSurfaceOutput(3, false, { error("clock must not be read") }, { _, _ ->
                error("timestamp overload must not be called")
            }, { index, render ->
                assertEquals(3, index); assertFalse(render); throw failure
            })
            fail("must propagate")
        } catch (e: IllegalStateException) { assertSame(failure, e) }
    }

    private fun root(): java.io.File {
        var dir = java.io.File(System.getProperty("user.dir")).absoluteFile
        while (!java.io.File(dir, "settings.gradle.kts").isFile) dir = checkNotNull(dir.parentFile)
        return dir
    }

    @Test fun `only two output release sites and one config emit change original owner lifecycle BitsUT`() {
        val path = "tv-receiver/src/main/kotlin/dev/tvlink/receiver/AsyncDecoder.kt"
        val original = checkNotNull(javaClass.getResourceAsStream("/decoder-baseline/TV-SURFACE-CLOCK-001.kt.txt")).use { it.readBytes() }
        val candidate = java.io.File(root(), path).readText()
        val prefix = candidate.substringBefore("\n/** Offline policy helper only;")
        assertTrue(candidate.contains("\n/** Offline policy helper only;"))
        assertEquals(2, prefix.split("codec.releaseOutputBuffer(index, use)").size - 1)
        assertFalse(prefix.contains("releaseSurfaceOutput"))
        assertFalse(prefix.contains("SurfaceRenderClock"))
        // Full byte equality covers current/size/config guards, closing, handler, exception/finally,
        // queueInputBuffer(frame.ptsUs), and every V2 release/rendered field and PTS lookup.
        assertArrayEquals(original, prefix.toByteArray(Charsets.UTF_8))
    }
}
