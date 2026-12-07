package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test
import dev.tvlink.protocol.VideoFailureOrigin.Origin
import dev.tvlink.protocol.VideoFailureOrigin.Signal
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentLinkedQueue

class VideoFailureOriginTest {
    @Test fun fixedSignalsRequireExactKnownMessage() {
        Signal.entries.filter { it.message != null }.forEach {
            assertEquals(it, VideoFailureOrigin.signal(IllegalStateException(it.message)))
            assertEquals(Signal.OTHER, VideoFailureOrigin.signal(IllegalStateException("${it.message} PRIVATE")))
        }
        assertEquals(Signal.OTHER, VideoFailureOrigin.signal(null))
        assertEquals(Signal.OTHER, VideoFailureOrigin.signal(RuntimeException("PRIVATE")))
    }
    @Test fun firstFailureAndSecondaryWriteStayDistinctAndBounded() {
        val first = VideoFailureOrigin.First()
        val initial = first.record(1, 1, Origin.PHONE_QUEUE_TICK, IllegalStateException("idr_wait_1500ms"))!!
        assertTrue(initial.contains("signal=3")); assertTrue(initial.contains("disposition=0"))
        assertTrue(first.record(1, 1, Origin.PHONE_WRITE, java.io.IOException("PRIVATE"), true)!!.contains("disposition=3"))
        assertNull(first.record(1, 1, Origin.PHONE_WRITE, null, true))
        assertTrue(first.record(1, 1, Origin.PHONE_QUEUE_OFFER, null)!!.contains("disposition=1"))
        repeat(100) { assertNull(first.record(1, 1, Origin.PHONE_QUEUE_OFFER, null)) }
        assertFalse(initial.contains("idr_wait"))
    }
    @Test fun staleAndFutureFailuresCannotConsumeNewGenerationFirst() {
        val first = VideoFailureOrigin.First()
        assertTrue(first.record(2, 1, Origin.TV_VIDEO_READ, null)!!.contains("disposition=2"))
        assertNull(first.record(2, 3, Origin.TV_VIDEO_READ, null))
        assertTrue(first.record(2, 2, Origin.TV_CONFIG, null)!!.contains("disposition=0"))
        assertNull(first.record(1, 1, Origin.TV_CONFIG, null))
        assertTrue(first.record(3, 3, Origin.TV_FRAME, null)!!.contains("disposition=0"))
    }
    @Test fun concurrentFailuresHaveExactlyOneInitiator() {
        val first = VideoFailureOrigin.First(); val start = CountDownLatch(1)
        val rows = ConcurrentLinkedQueue<String>()
        val threads = List(24) { Thread { start.await(); first.record(1, 1, Origin.TV_DECODER_CALLBACK, null)?.let { rows.add(it) } }.apply { start() } }
        start.countDown(); threads.forEach { it.join() }
        assertEquals(1, rows.count { it.contains("disposition=0") })
        assertEquals(2, rows.size)
    }
    @Test fun cancellationIsRedactedAndObserverCannotReplaceProductException() {
        val first = VideoFailureOrigin.First()
        val row = first.record(1, 1, Origin.PHONE_WRITE, java.util.concurrent.CancellationException("PRIVATE"))!!
        assertTrue(row.contains("errorcategory=2")); assertFalse(row.contains("PRIVATE"))
        val original = java.io.IOException("product")
        try {
            try { throw original } catch (e: java.io.IOException) {
                VideoFailureOrigin.safely { throw IllegalStateException("observer") }
                throw e
            }
        } catch (actual: java.io.IOException) { assertSame(original, actual) }
    }
    @Test fun expiryUsesNumericFixedSignalWithoutException() {
        val row = VideoFailureOrigin.First().record(1, 1, Origin.TV_INPUT_EXPIRE, null, fixedSignal = Signal.SLOT_EXPIRY)!!
        assertTrue(row.contains("origin=11 signal=9 errorcategory=0 disposition=0"))
    }
}
