package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MediaRebindStateTest {
    private val session = "A".repeat(32)
    private fun active(coordinator: Boolean = true, clock: () -> Long = System::nanoTime): MediaRebindState =
        MediaRebindState(session, 7, coordinator, clock).also {
            assertTrue(it.configIdr(1, true)); assertTrue(it.firstFrame(it.binding))
        }
    private fun finish(state: MediaRebindState) {
        val t = state.binding
        assertTrue(state.resourcesReleased(t, true)); assertTrue(state.offered(t))
        assertTrue(state.bound(t)); assertTrue(state.ready(t))
        assertFalse(state.firstFrame(t)); assertTrue(state.configIdr(t.generation, true))
        assertTrue(state.firstFrame(t))
    }

    @Test fun `wire binds version session request generation and cause BitsUT`() {
        val t = MediaBinding(session, 7, 2, MediaBinding.Cause.WRITE)
        assertEquals(t, MediaBinding.parse(t.encode()))
        val corrupt = t.encode().also { it[3] = 2 }
        assertThrows(IllegalArgumentException::class.java) { MediaBinding.parse(corrupt) }
        assertThrows(IllegalArgumentException::class.java) { MediaBinding.parse(t.encode() + byteArrayOf(1)) }
        val input = t.withPayload(TargetInput(Control.BACK).encode())
        assertEquals(t, MediaBinding.parse(input, 9))
        assertEquals(Control.BACK, TargetInput.decode(input.copyOfRange(MediaBinding.SIZE, input.size)).kind)
    }
    @Test fun `wrong scope authorization and future failure do not touch current BitsUT`() {
        val s = active(); val old = s.binding; val failure = old.copy(cause = MediaBinding.Cause.EOF)
        for (bad in listOf(failure.copy(session = "B".repeat(32)), failure.copy(request = 8), failure.copy(generation = 2)))
            assertEquals(MediaRebindState.Decision.REJECTED, s.failure(bad, true, true))
        assertEquals(MediaRebindState.Decision.REJECTED, s.failure(failure, false, true))
        assertEquals(MediaRebindState.Decision.REJECTED, s.failure(failure, true, false))
        assertEquals(old, s.binding); assertTrue(s.input(old))
    }
    @Test fun `concurrent phone and TV failures allocate one generation BitsUT`() {
        val s = active(); val token = s.binding; val pool = Executors.newFixedThreadPool(2)
        val go = CountDownLatch(1)
        try {
            val results = listOf(MediaBinding.Cause.EOF, MediaBinding.Cause.WRITE).map { cause ->
                pool.submit<MediaRebindState.Decision> { go.await(); s.failure(token.copy(cause = cause), true, true) }
            }
            go.countDown()
            assertEquals(setOf(MediaRebindState.Decision.START, MediaRebindState.Decision.MERGED), results.map { it.get(1, TimeUnit.SECONDS) }.toSet())
            assertEquals(2L, s.binding.generation); assertFalse(s.input(token)); assertFalse(s.callback(1))
            finish(s); assertFalse(s.firstFrame(token)); assertFalse(s.input(token)); assertTrue(s.input(s.binding))
        } finally { pool.shutdownNow() }
    }
    @Test fun `old decoder or writer not released stops request before offer BitsUT`() {
        val s = active()
        assertEquals(MediaRebindState.Decision.START, s.failure(s.binding.copy(cause = MediaBinding.Cause.DECODER), true, true))
        val token = s.binding
        assertFalse(s.offered(token))
        assertFalse(s.resourcesReleased(token, false))
        assertEquals(MediaRebindState.Phase.FAILED, s.state)
        assertFalse(s.resourcesReleased(token, true)); assertFalse(s.offered(token)); assertFalse(s.callback(token.generation))
    }
    @Test fun `two attempts in rolling ten seconds includes recovery successes BitsUT`() {
        var ns = 0L; val s = active(clock = { ns })
        repeat(2) {
            assertEquals(MediaRebindState.Decision.START, s.failure(s.binding.copy(cause = MediaBinding.Cause.WRITE), true, true))
            finish(s); ns += 1_000_000_000L
        }
        assertEquals(MediaRebindState.Decision.EXHAUSTED, s.failure(s.binding.copy(cause = MediaBinding.Cause.EOF), true, true))
        assertFalse(s.input(s.binding)); assertFalse(s.callback(s.binding.generation))
    }
    @Test fun `rolling budget expires exactly at ten seconds BitsUT`() {
        var ns = 0L; val s = active(clock = { ns })
        repeat(2) {
            assertEquals(MediaRebindState.Decision.START, s.failure(s.binding.copy(cause = MediaBinding.Cause.WRITE), true, true)); finish(s)
            ns += 1_000_000_000L
        }
        ns = 10_000_000_000L
        assertEquals(MediaRebindState.Decision.START, s.failure(s.binding.copy(cause = MediaBinding.Cause.EOF), true, true))
        assertEquals(4L, s.binding.generation)
    }
    @Test fun `phone rejects replay wrong scope cause and out of order offers BitsUT`() {
        val s = active(false); val old = s.binding
        val offer = old.copy(generation = 2, cause = MediaBinding.Cause.WRITE)
        for (bad in listOf(offer.copy(session = "B".repeat(32)), offer.copy(request = 9), offer.copy(generation = 3), offer.copy(cause = MediaBinding.Cause.INITIAL)))
            assertFalse(s.adopt(bad, true, true))
        assertEquals(old, s.binding); assertTrue(s.input(old))
        assertFalse(s.adopt(offer, false, true)); assertFalse(s.adopt(offer, true, false))
        assertTrue(s.adopt(offer, true, true)); assertFalse(s.adopt(offer, true, true))
        assertFalse(s.adopt(offer.copy(generation = 3), true, true))
        finish(s); assertFalse(s.input(old))
    }
    @Test fun `ready and first frame cannot skip release bind config IDR or replay BitsUT`() {
        val s = active(); val old = s.binding
        s.failure(old.copy(cause = MediaBinding.Cause.EOF), true, true); val t = s.binding
        assertFalse(s.bound(t)); assertFalse(s.ready(t)); assertFalse(s.firstFrame(t)); assertFalse(s.configIdr(2, true))
        assertTrue(s.resourcesReleased(t, true)); assertTrue(s.offered(t)); assertFalse(s.offered(t))
        assertTrue(s.bound(t)); assertFalse(s.ready(t.copy(cause = MediaBinding.Cause.WRITE)))
        assertTrue(s.ready(t)); assertFalse(s.ready(t)); assertFalse(s.configIdr(1, true)); assertFalse(s.configIdr(2, false))
        assertFalse(s.firstFrame(t)); assertTrue(s.configIdr(2, true)); assertTrue(s.firstFrame(t)); assertFalse(s.firstFrame(t))
    }
    @Test fun `late offer never extends a locally started five second deadline BitsUT`() {
        var ns = 0L; val s = active(false) { ns }; val old = s.binding
        s.failure(old.copy(cause = MediaBinding.Cause.WRITE), true, true)
        ns = 5_000_000_000L
        assertTrue(s.expired()); assertEquals(0L, s.remainingMs())
        assertFalse(s.adopt(old.copy(generation = 2, cause = MediaBinding.Cause.EOF), true, true))
        assertEquals(old, s.binding)
    }
    @Test fun `connect offer bound ready share one five second budget BitsUT`() {
        var ns = 0L; val s = active(clock = { ns }); s.failure(s.binding.copy(cause = MediaBinding.Cause.EOF), true, true)
        val t = s.binding; ns = 4_000_000_000L
        assertEquals(1000L, s.remainingMs()); assertTrue(s.resourcesReleased(t, true)); assertTrue(s.offered(t))
        ns = 5_000_000_000L; assertFalse(s.bound(t)); assertFalse(s.ready(t))
    }
    @Test fun `cancel END and authorization loss prevent late work from reviving BitsUT`() {
        for (phase in 0..3) {
            val s = active(); val old = s.binding; s.failure(old.copy(cause = MediaBinding.Cause.WRITE), true, true); val t = s.binding
            if (phase > 0) { s.resourcesReleased(t, true); s.offered(t) }
            if (phase > 1) s.bound(t)
            if (phase > 2) s.ready(t)
            assertFalse(s.end(old.copy(request = 999))); assertFalse(s.end(old.copy(cause = MediaBinding.Cause.EOF)))
            assertTrue(s.end(old)); assertTrue(s.acknowledgeEnd(old)); assertFalse(s.end(old))
            assertFalse(s.ready(t)); assertFalse(s.callback(t.generation)); assertFalse(s.firstFrame(t))
            assertEquals(MediaRebindState.Decision.REJECTED, s.failure(t.copy(cause = MediaBinding.Cause.EOF), true, true))
        }
        val phone = active(false); val offer = phone.binding.copy(generation = 2, cause = MediaBinding.Cause.WRITE)
        phone.cancel(); assertFalse(phone.adopt(offer, true, true)); assertFalse(phone.input(phone.binding))
    }
    @Test fun `EOF pending normal END cancels before any new generation and real failure can resume BitsUT`() {
        val normal = active(); val old = normal.binding
        assertTrue(normal.awaitNormalEnd(old)); assertTrue(normal.pendingEnd(old))
        assertFalse(normal.input(old)); assertFalse(normal.callback(1)); assertEquals(old, normal.binding)
        assertTrue(normal.end(old)); assertFalse(normal.pendingEnd(old)); assertTrue(normal.acknowledgeEnd(old))
        assertEquals(MediaRebindState.Decision.REJECTED, normal.failure(old.copy(cause = MediaBinding.Cause.EOF), true, true))
        val broken = active(); val token = broken.binding
        assertTrue(broken.awaitNormalEnd(token))
        assertEquals(MediaRebindState.Decision.START, broken.failure(token.copy(cause = MediaBinding.Cause.EOF), true, true))
        assertEquals(2L, broken.binding.generation); finish(broken)
    }
    @Test fun `submillisecond remaining budget never schedules an alarm before the deadline BitsUT`() {
        var ns = 0L; val s = active(clock = { ns })
        s.failure(s.binding.copy(cause = MediaBinding.Cause.WRITE), true, true)
        ns = 4_999_500_000L
        assertEquals(1L, s.remainingMs()); assertFalse(s.expired())
        ns = 5_000_000_000L
        assertEquals(0L, s.remainingMs()); assertTrue(s.expired())
    }
}
