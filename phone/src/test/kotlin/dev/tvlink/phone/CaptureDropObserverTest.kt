package dev.tvlink.phone

import dev.tvlink.protocol.ProbeMedia
import dev.tvlink.protocol.ProbeMedia.Size
import dev.tvlink.protocol.RecoveryVideo
import dev.tvlink.protocol.RecoveringVideoQueue
import org.junit.Assert.*
import org.junit.Test

class CaptureDropObserverTest {
    private fun queue() = RecoveringVideoQueue { 0L }
    private fun start(queue: RecoveringVideoQueue) {
        queue.start(Size(1920, 1080).encode(), ProbeMedia.config(
            byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0x1e), byteArrayOf(0, 0, 0, 1, 0x68, 1)))
    }

    @Test fun `every initial dependency drop has numeric id count BitsUT`() {
        val queue = queue()
        val drops = mutableListOf<Pair<Long, Long>>()
        queue.observeDrops { id, count, _ -> drops.add(id to count) }
        start(queue)
        repeat(16) { queue.offer(it + 1L, it + 1L, byteArrayOf(0, 0, 0, 1, 0x41, 1), RecoveryVideo.Kind.DELTA) }
        assertEquals((1L..16L).map { it to it }, drops)
        assertEquals(1L, queue.currentEpoch)
        queue.close()
    }

    @Test fun `observer failure cannot alter dependency policy BitsUT`() {
        val observed = queue()
        val baseline = queue()
        observed.observeDrops { _, _, _ -> error("observer failure") }
        for (queue in listOf(observed, baseline)) {
            start(queue)
            queue.offer(1, 1, byteArrayOf(0, 0, 0, 1, 0x41, 1), RecoveryVideo.Kind.DELTA)
            queue.offer(2, 2, byteArrayOf(0, 0, 0, 1, 0x65, 1), RecoveryVideo.Kind.IDR)
        }
        assertEquals(baseline.currentEpoch, observed.currentEpoch)
        assertEquals(baseline.retainedBytes, observed.retainedBytes)
        repeat(3) {
            val a = baseline.poll()!!
            val b = observed.poll()!!
            assertEquals(a.type, b.type)
            assertEquals(a.frame, b.frame)
            assertArrayEquals(a.bytes, b.bytes)
            baseline.complete(a); observed.complete(b)
        }
        assertNull(observed.poll())
        observed.close(); baseline.close()
    }
}
