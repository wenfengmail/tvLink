package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MediaRebindQueueTest {
    private val config = ProbeMedia.config(byteArrayOf(0, 0, 0, 1, 0x67, 1), byteArrayOf(0, 0, 0, 1, 0x68, 1))
    private val idr = byteArrayOf(0, 0, 0, 1, 0x65, 1)
    private val delta = byteArrayOf(0, 0, 0, 1, 0x41, 1)

    @Test fun `fresh queue starts at config epoch one and drops delta GOP until actual IDR BitsUT`() {
        val old = RecoveringVideoQueue(); old.start(ProbeMedia.Size(1920, 1080).encode(), config)
        old.offer(1, 1, idr, RecoveryVideo.Kind.IDR)
        val held = checkNotNull(old.poll()); old.close()
        assertNull(old.poll()); assertNull(old.copyIfOpen { fail("closed generation allocated payload"); idr })
        old.complete(held); assertEquals(0, old.retainedBytes)
        val fresh = RecoveringVideoQueue(); fresh.start(ProbeMedia.Size(1920, 1080).encode(), config)
        assertTrue(fresh.takeSync())
        fresh.offer(50, 50, delta, RecoveryVideo.Kind.DELTA)
        fresh.offer(51, 51, delta, RecoveryVideo.Kind.DELTA)
        fresh.offer(52, 52, idr, RecoveryVideo.Kind.IDR)
        val records = mutableListOf<RecoveringVideoQueue.Packet>()
        while (true) { val p = fresh.poll() ?: break; records.add(p); fresh.complete(p) }
        assertEquals(listOf(SecureLink.Type.START, SecureLink.Type.CONFIG, SecureLink.Type.FRAME), records.map { it.type })
        assertEquals(1L, RecoveryVideo.parseConfig(records[1].bytes).first)
        assertEquals(52L, RecoveryVideo.parseFrame(records[2].bytes).frame.id)
        assertTrue(checkNotNull(fresh.snapshot(true)).contains("dropped=2"))
        fresh.close()
    }
    @Test fun `abort records the entire unsent GOP while retaining only the old writer BitsUT`() {
        val q = RecoveringVideoQueue(); val drops = mutableListOf<Pair<Long, String>>()
        q.observeDrops { id, _, reason -> drops.add(id to reason) }
        q.start(ProbeMedia.Size(1920, 1080).encode(), config)
        q.offer(1, 1, idr, RecoveryVideo.Kind.IDR)
        val start = checkNotNull(q.poll()); q.complete(start)
        val held = checkNotNull(q.poll())
        q.offer(2, 2, delta, RecoveryVideo.Kind.DELTA)
        q.abortForRebind()
        assertEquals(listOf(1L to "MEDIA_REBIND", 2L to "MEDIA_REBIND"), drops)
        assertEquals(held.bytes.size, q.retainedBytes)
        assertNull(q.poll()); q.complete(held, false)
        assertEquals(0, q.retainedBytes)
        q.abortForRebind(); assertEquals(2, drops.size)
    }
    @Test fun `new receiver rejects initial delta and never accepts a gap within current GOP BitsUT`() {
        val receiver = RecoveryReceiver(); receiver.config(RecoveryVideo.config(1, config))
        assertThrows(IllegalStateException::class.java) { receiver.frame(RecoveryVideo.parseFrame(RecoveryVideo.frame(1, 30, 30, delta, RecoveryVideo.Kind.DELTA))) }
        receiver.close()
        val fresh = RecoveryReceiver(); fresh.config(RecoveryVideo.config(1, config))
        assertTrue(fresh.frame(RecoveryVideo.parseFrame(RecoveryVideo.frame(1, 32, 32, idr, RecoveryVideo.Kind.IDR))))
        assertThrows(IllegalStateException::class.java) { fresh.frame(RecoveryVideo.parseFrame(RecoveryVideo.frame(1, 34, 34, delta, RecoveryVideo.Kind.DELTA))) }
        fresh.close()
    }
    @Test(timeout = 5000) fun `live old reader decoder owner never passes handoff gate BitsUT`() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val old = Thread { entered.countDown(); release.await() }.apply { start() }
        try {
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            assertFalse(MediaThreadHandoff.stopped(old, 20, 20))
            val state = MediaRebindState("A".repeat(32), 7, true)
            state.failure(state.binding.copy(cause = MediaBinding.Cause.DECODER), true, true)
            assertFalse(state.resourcesReleased(state.binding, MediaThreadHandoff.stopped(old, 20, 20)))
            assertFalse(state.offered(state.binding))
            release.countDown(); assertTrue(MediaThreadHandoff.stopped(old, 1000, 1000))
            assertFalse(state.resourcesReleased(state.binding, true))
        } finally { release.countDown(); old.join(1000) }
    }
    @Test fun `zero exhausted budget and self join cannot become infinite wait BitsUT`() {
        assertThrows(IllegalArgumentException::class.java) { MediaThreadHandoff.stopped(null, 0, 1000) }
        assertThrows(IllegalStateException::class.java) { MediaThreadHandoff.stopped(Thread.currentThread(), 1000, 1000) }
        assertTrue(MediaThreadHandoff.stopped(null, 1, 1000))
    }
}
