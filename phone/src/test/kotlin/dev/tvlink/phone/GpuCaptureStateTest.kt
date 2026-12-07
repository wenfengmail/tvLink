package dev.tvlink.phone

import org.junit.Assert.*
import org.junit.Test

class GpuCaptureStateTest {
    private val post = 28_099_657_612_000L
    private val boundary = longArrayOf(2,0,post - 10_000_000,post,post + 1_000_000_000,post + 200_000)
    private fun state() = GpuCaptureState(7).also { assertTrue(it.start(7,boundary)) }
    private fun frame(s: GpuCaptureState, ts: Long, now: Long = post + 100_000_000, w: Int = 1920, h: Int = 1080) =
        s.frame(7,ts,now,w,h)

    @Test fun `new capture keeps ns but gates encoder us once BitsUT`() {
        val s = state()
        assertEquals(GpuCaptureState.Frame.ACCEPT,frame(s,post + 999))
        assertEquals(1L,s.capturedUnique)
        assertEquals(SourceFrameGate.Decision.ACCEPT,s.sourceDecision)
    }
    @Test fun `zero negative timestamps never qualify BitsUT`() {
        val s = state()
        assertEquals(GpuCaptureState.Frame.ZERO,frame(s,0))
        assertEquals(GpuCaptureState.Frame.ZERO,frame(s,-1))
        assertEquals(0L,s.capturedUnique)
        assertEquals(2L,s.rejected)
        assertEquals(GpuCaptureState.Frame.ACCEPT,frame(s,post + 1000))
    }
    @Test fun `duplicate and reversed timestamps reject without new capture BitsUT`() {
        val s = state()
        assertEquals(GpuCaptureState.Frame.ACCEPT,frame(s,post + 20_000))
        assertEquals(GpuCaptureState.Frame.REVERSED,frame(s,post + 20_000))
        assertEquals(GpuCaptureState.Frame.REVERSED,frame(s,post + 19_000))
        assertEquals(1L,s.capturedUnique)
        assertEquals(GpuCaptureState.Frame.ACCEPT,frame(s,post + 21_000))
    }
    @Test fun `distinct ns in same encoder us does not repeat PTS BitsUT`() {
        val s = state()
        assertEquals(GpuCaptureState.Frame.ACCEPT,frame(s,post + 1000))
        assertEquals(GpuCaptureState.Frame.SOURCE_GATE,frame(s,post + 1999))
        assertEquals(SourceFrameGate.Decision.REVERSED,s.sourceDecision)
        assertEquals(2L,s.capturedUnique)
    }
    @Test fun `preboundary latest candidate is never resent at start BitsUT`() {
        val s = GpuCaptureState(7)
        assertEquals(GpuCaptureState.Frame.NOT_STARTED,frame(s,post + 1000))
        assertTrue(s.start(7,boundary))
        assertEquals(GpuCaptureState.Frame.REVERSED,frame(s,post + 1000))
        assertEquals(GpuCaptureState.Frame.ACCEPT,frame(s,post + 2000))
    }
    @Test fun `old display timestamp before first post rejects BitsUT`() {
        val s = state()
        assertEquals(GpuCaptureState.Frame.SOURCE_GATE,frame(s,post - 1000))
        assertEquals(SourceFrameGate.Decision.BEFORE_POST,s.sourceDecision)
        assertEquals(GpuCaptureState.Frame.ACCEPT,frame(s,post + 1000))
    }
    @Test fun `future capture and exclusive end reject BitsUT`() {
        val s = state()
        assertEquals(GpuCaptureState.Frame.SOURCE_GATE,frame(s,post + 200_000_000))
        assertEquals(SourceFrameGate.Decision.FUTURE,s.sourceDecision)
        assertEquals(GpuCaptureState.Frame.SOURCE_GATE,frame(s,boundary[4],boundary[4] + 1000))
        assertEquals(SourceFrameGate.Decision.AFTER_WINDOW,s.sourceDecision)
    }
    @Test fun `invalid absent and replacement boundaries cannot start BitsUT`() {
        val s = GpuCaptureState(7)
        assertFalse(s.start(7,longArrayOf()))
        assertFalse(s.start(8,boundary))
        assertFalse(s.start(7,boundary.copyOf().apply { this[0] = 1 }))
        assertFalse(s.start(7,boundary.copyOf().apply { this[5] = post - 1 }))
        assertTrue(s.start(7,boundary))
        assertFalse(s.start(7,boundary))
    }
    @Test fun `native size mismatches do not contaminate valid timestamp BitsUT`() {
        val s = state()
        for ((w,h) in listOf(1280 to 720,1080 to 1920,3840 to 2160,0 to 0,1920 to 1079)) {
            assertEquals(GpuCaptureState.Frame.SIZE,frame(s,post + 1000,w=w,h=h))
        }
        assertEquals(0L,s.capturedUnique)
        assertEquals(GpuCaptureState.Frame.ACCEPT,frame(s,post + 1000))
    }
    @Test fun `many callbacks have one runnable and latest receipt BitsUT`() {
        val s = state()
        assertEquals(GpuCaptureState.Callback.SCHEDULE,s.callback(7,post))
        repeat(99) { assertEquals(GpuCaptureState.Callback.COALESCED,s.callback(7,post + it + 1)) }
        assertEquals(100L,s.claim())
        assertEquals(post + 99,s.claimedReceiptNs)
        assertEquals(99L,s.coalesced)
        assertEquals(99L,s.unclaimed)
        assertEquals(0L,s.claim())
        assertFalse(s.finish())
    }
    @Test fun `callback during draw schedules only latest next job BitsUT`() {
        val s = state()
        s.callback(7,post); assertEquals(1L,s.claim())
        s.callback(7,post + 1); s.callback(7,post + 2)
        assertTrue(s.finish()); assertEquals(3L,s.claim())
        assertFalse(s.finish())
        assertEquals(1L,s.unclaimed)
        assertEquals(GpuCaptureState.Callback.SCHEDULE,s.callback(7,post + 3))
    }
    @Test fun `no callback never becomes capture or frame count BitsUT`() {
        val s = state()
        assertEquals(0L,s.sequence); assertEquals(0L,s.claim()); assertFalse(s.finish())
        assertEquals(0L,s.capturedUnique)
    }
    @Test fun `cancel pending and late callbacks cannot restart old encoder BitsUT`() {
        val s = state()
        s.callback(7,post); s.callback(7,post + 1)
        s.cancel(); s.cancel()
        assertEquals(2L,s.unclaimed)
        assertEquals(0L,s.claim()); assertFalse(s.finish())
        assertEquals(GpuCaptureState.Callback.CLOSED,s.callback(7,post + 2))
        assertEquals(GpuCaptureState.Frame.CLOSED,frame(s,post + 1000))
        assertFalse(s.start(7,boundary))
        assertEquals(1L,s.late)
    }
    @Test fun `cancel in flight prevents accepted frame and reschedule BitsUT`() {
        val s = state()
        s.callback(7,post); s.claim(); s.cancel()
        assertEquals(GpuCaptureState.Frame.CLOSED,frame(s,post + 1000))
        assertFalse(s.finish())
    }
    @Test fun `late owner and switched request cannot feed fresh owner BitsUT`() {
        val s = state()
        assertEquals(GpuCaptureState.Callback.REQUEST,s.callback(8,post))
        assertEquals(GpuCaptureState.Frame.REQUEST,s.frame(8,post + 1000,post + 2000,1920,1080))
        assertEquals(0L,s.sequence); assertEquals(0L,s.capturedUnique)
        s.cancel()
        val fresh = GpuCaptureState(8)
        assertEquals(GpuCaptureState.Callback.REQUEST,fresh.callback(7,post))
        assertTrue(fresh.start(8,boundary))
        assertEquals(GpuCaptureState.Frame.ACCEPT,fresh.frame(8,post + 1000,post + 200_000,1920,1080))
    }
    @Test fun `invalid request and callback clock refuse runnable BitsUT`() {
        assertEquals(GpuCaptureState.Callback.REQUEST,GpuCaptureState(0).callback(0,post))
        assertFalse(GpuCaptureState(0).start(0,boundary))
        val s = state()
        assertEquals(GpuCaptureState.Callback.REQUEST,s.callback(7,0))
        assertEquals(GpuCaptureState.Callback.REQUEST,s.callback(7,-1))
        assertEquals(0L,s.claim())
    }
    @Test fun `pending native owner blocks session replacement BitsUT`() {
        val lease = GpuCaptureLease<Any>(); val old = Any(); val fresh = Any()
        assertTrue(lease.idle()); assertTrue(lease.claim(old)); assertFalse(lease.idle())
        assertFalse(lease.claim(fresh))
        assertFalse(lease.release(old,false,true,true)); assertFalse(lease.idle())
        assertFalse(lease.release(old,true,false,true)); assertFalse(lease.idle())
        assertFalse(lease.release(old,true,true,false)); assertFalse(lease.idle())
        assertTrue(lease.release(old,true,true,true)); assertTrue(lease.idle())
        assertTrue(lease.claim(fresh)); assertFalse(lease.release(old,true,true,true))
    }
    @Test fun `equal but different owner cannot release lease BitsUT`() {
        val lease = GpuCaptureLease<String>()
        val owner = String(charArrayOf('a')); val impostor = String(charArrayOf('a'))
        assertTrue(lease.claim(owner)); assertEquals(owner,impostor)
        assertFalse(lease.release(impostor,true,true,true)); assertFalse(lease.idle())
        assertTrue(lease.release(owner,true,true,true))
    }
    @Test fun `prepare draws fresh texture and formal never repeats preparation BitsUT`() {
        val s = GpuCaptureState(7)
        assertTrue(s.prepare(7)); assertFalse(s.prepare(7))
        assertEquals(GpuCaptureState.Frame.PREPARE,frame(s,post - 2000))
        assertEquals(GpuCaptureState.Frame.REVERSED,frame(s,post - 2000))
        assertEquals(GpuCaptureState.Frame.SOURCE_GATE,frame(s,post - 1001))
        assertTrue(s.start(7,boundary)); assertFalse(s.prepare(7))
        assertEquals(GpuCaptureState.Frame.REVERSED,frame(s,post - 1001))
        assertEquals(GpuCaptureState.Frame.SOURCE_GATE,frame(s,post - 1000))
        assertEquals(GpuCaptureState.Frame.ACCEPT,frame(s,post + 1000))
    }
    @Test fun `formal boundary discards reserved preparation tick without replay BitsUT`() {
        val s = GpuCaptureState(7); val pacer = CapturePacer(7)
        assertTrue(s.prepare(7)); s.callback(7,post - 2000); val seq = s.claim()
        assertEquals(GpuCaptureState.Frame.PREPARE,frame(s,post - 2000))
        assertTrue(pacer.offer(7,seq,post - 2000,post)); assertNotNull(pacer.schedule(post))
        pacer.discard(); assertNull(pacer.tick(7,post + 200_000))
        assertEquals(1L,pacer.discarded); assertTrue(s.start(7,boundary))
        assertEquals(GpuCaptureState.Frame.REVERSED,frame(s,post - 2000))
        assertEquals(GpuCaptureState.Frame.ACCEPT,frame(s,post + 1000))
    }
    @Test fun `cancel during preparation forbids formal and callback restart BitsUT`() {
        val s = GpuCaptureState(7); assertTrue(s.prepare(7)); s.cancel()
        assertFalse(s.prepare(7)); assertFalse(s.start(7,boundary))
        assertEquals(GpuCaptureState.Frame.CLOSED,frame(s,post + 1000))
        assertEquals(GpuCaptureState.Callback.CLOSED,s.callback(7,post))
    }
    @Test fun `owner snapshot needs actual observation and expires at query start BitsUT`() {
        val live = GpuOwnerSnapshot(100)
        assertFalse(live.live(1000)); live.refresh(1000,true)
        assertTrue(live.live(1099)); assertFalse(live.live(1100)); assertFalse(live.live(999))
        live.refresh(1100,true); assertTrue(live.live(1101))
        live.refresh(1102,false); assertFalse(live.live(1102))
        live.refresh(1103,true); assertFalse(live.live(1103))
    }
    @Test fun `revocation and reversed observations cannot revive old owner BitsUT`() {
        val live = GpuOwnerSnapshot(100); live.refresh(1000,true); live.refresh(999,true)
        assertFalse(live.live(1001)); live.refresh(1002,true); assertFalse(live.live(1002))
        val fresh = GpuOwnerSnapshot(100); fresh.refresh(1000,true); fresh.revoke()
        fresh.refresh(1001,true); assertFalse(fresh.live(1001))
    }
    @Test fun `formal cannot reuse preparation encoder microsecond BitsUT`() {
        val s = GpuCaptureState(7); assertTrue(s.prepare(7))
        assertEquals(GpuCaptureState.Frame.PREPARE,frame(s,post + 1000))
        assertTrue(s.start(7,boundary))
        assertEquals(GpuCaptureState.Frame.SOURCE_GATE,frame(s,post + 1999))
        assertEquals(SourceFrameGate.Decision.REVERSED,s.sourceDecision)
        assertEquals(GpuCaptureState.Frame.ACCEPT,frame(s,post + 2000))
    }
    @Test fun `GL owner refuses foreign thread release and rebinding BitsUT`() {
        val owner = GpuThreadOwner(); owner.bind(); owner.checkCurrent()
        val errors = java.util.concurrent.atomic.AtomicInteger()
        val foreign = Thread {
            try { owner.checkCurrent() } catch (e: IllegalStateException) { errors.incrementAndGet() }
            try { owner.bind() } catch (e: IllegalStateException) { errors.incrementAndGet() }
        }
        foreign.start(); foreign.join(1000)
        assertFalse(foreign.isAlive); assertEquals(2,errors.get()); owner.checkCurrent()
    }
}
