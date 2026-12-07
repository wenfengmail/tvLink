package dev.tvlink.phone

import org.junit.Assert.*
import org.junit.Test

class CapturePacerTest {
    private val base = 1_000_000_000L
    private fun put(p: CapturePacer, n: Long, now: Long, ts: Long = now) = p.offer(7, n, ts, now)
    private fun step(p: CapturePacer, n: Long, now: Long): CapturePacer.Candidate? {
        assertTrue(put(p,n,now)); assertNotNull(p.schedule(now)); return p.tick(7,now)
    }
    @Test fun `source30 cannot become synthetic60 BitsUT`() {
        val p = CapturePacer(7)
        for (i in 0L until 1800) {
            val now = base + i * 1_000_000_000 / 30
            assertEquals(now, step(p,i+1,now)!!.timestampNs)
            assertNull(p.schedule(now+16_000_000)); assertNull(p.tick(7,now+16_000_000))
        }
        assertEquals(1800L,p.submitted); assertEquals(0L,p.replaced)
    }
    @Test fun `source60 rational slots retain all real candidates BitsUT`() {
        val p = CapturePacer(7)
        for (i in 0L until 3600) {
            val now = base + (i * 1_000_000_000 + 59) / 60
            assertEquals(i+1,step(p,i+1,now)!!.sequence)
        }
        assertEquals(3600L,p.submitted); assertEquals(0L,p.replaced)
    }
    @Test fun `jitter within slots retains original timestamps BitsUT`() {
        val p = CapturePacer(7)
        // GPU scheduling jitter is after arrival; two candidates never occupy the same slot.
        for (i in 0L until 600) {
            val timestamp = base + (i * 1_000_000_000 + 59) / 60
            val now = timestamp + if (i == 0L) 0 else (i%3)*100_000
            assertTrue(put(p,i+1,now,timestamp)); assertNotNull(p.schedule(now))
            assertEquals(timestamp,p.tick(7,now)!!.timestampNs)
        }
        assertEquals(600L,p.submitted)
    }
    @Test fun `source120 replaces latest explicitly without catchup BitsUT`() {
        val p = CapturePacer(7)
        assertNotNull(step(p,1,base))
        for (i in 1L until 60) {
            val slot = base + (i*1_000_000_000+59)/60
            assertTrue(put(p,2*i,slot-8_000_000)); assertEquals(slot,p.schedule(slot-8_000_000))
            assertTrue(put(p,2*i+1,slot)); assertNull(p.schedule(slot))
            assertEquals(2*i+1,p.tick(7,slot)!!.sequence)
        }
        assertEquals(60L,p.submitted); assertEquals(59L,p.replaced)
    }
    @Test fun `singleflight timer and no callback cannot submit BitsUT`() {
        val p = CapturePacer(7)
        assertNull(p.schedule(base)); assertNull(p.tick(7,base))
        assertTrue(put(p,1,base)); assertNotNull(p.schedule(base)); repeat(1000) { assertNull(p.schedule(base)) }
        assertNotNull(p.tick(7,base)); assertNull(p.tick(7,base)); assertNull(p.schedule(base))
    }
    @Test fun `early tick is rescheduled and exact boundary allowed BitsUT`() {
        val p = CapturePacer(7); step(p,1,base)
        put(p,2,base+1_000_000); val due=p.schedule(base+1_000_000)!!
        assertEquals(base+16_666_667,due); assertNull(p.tick(7,due-1))
        assertEquals(due,p.schedule(due-1)); assertNotNull(p.tick(7,due))
    }
    @Test fun `long stall skips slots never emits backlog burst BitsUT`() {
        val p = CapturePacer(7); step(p,1,base)
        put(p,2,base+1_000_000); p.schedule(base+1_000_000)
        assertNotNull(p.tick(7,base+3_000_000_000))
        assertTrue(put(p,3,base+3_000_001_000))
        assertEquals(base+3_016_666_667,p.schedule(base+3_000_001_000))
        assertNull(p.tick(7,base+3_000_001_000))
    }
    @Test fun `duplicate ns us reversed future and sequence never accepted BitsUT`() {
        val p=CapturePacer(7); step(p,1,base)
        assertFalse(put(p,2,base+10_000,base)); assertFalse(put(p,2,base+10_000,base+999))
        assertFalse(put(p,2,base+10_000,base-1000)); assertFalse(put(p,2,base+10_000,base+11_000))
        assertFalse(put(p,1,base+10_000)); assertEquals(5L,p.rejected)
        assertTrue(put(p,2,base+10_000))
    }
    @Test fun `wrong request and invalid identity do not mutate candidate BitsUT`() {
        val p=CapturePacer(7)
        assertFalse(p.offer(8,1,base,base)); assertFalse(put(p,0,base)); assertFalse(put(p,1,base,0))
        assertFalse(CapturePacer(0).offer(0,1,base,base)); assertTrue(put(p,1,base))
        p.schedule(base); assertNull(p.tick(8,base)); assertNotNull(p.schedule(base)); assertNotNull(p.tick(7,base))
    }
    @Test fun `cancel timer callback update and repeated stop never revive BitsUT`() {
        val p=CapturePacer(7); put(p,1,base); p.schedule(base); p.cancel(); p.cancel()
        assertEquals(1L,p.cancelledCandidates); assertNull(p.tick(7,base)); assertNull(p.schedule(base))
        assertFalse(put(p,2,base+1000)); assertEquals(0L,p.submitted)
    }
    @Test fun `clock reversal fails closed BitsUT`() {
        val p=CapturePacer(7); put(p,1,base); p.schedule(base)
        assertNull(p.tick(7,base-1)); assertFalse(put(p,2,base+1000)); assertNull(p.schedule(base+1000))
    }
    @Test fun `clock overflow never produces negative next deadline BitsUT`() {
        val p=CapturePacer(7); val now=Long.MAX_VALUE-1000
        assertTrue(put(p,1,now)); p.schedule(now); assertNull(p.tick(7,now))
        assertNull(p.schedule(now)); assertEquals(1L,p.cancelledCandidates)
    }
    @Test fun `thirdparty needs explicit current owner and fresh capture BitsUT`() {
        val s=GpuCaptureState(7,false)
        assertFalse(s.start(7,longArrayOf(2,0,1,2,3,2)))
        assertFalse(s.startTarget(7,false)); assertFalse(s.startTarget(8,true))
        assertEquals(GpuCaptureState.Frame.NOT_STARTED,s.frame(7,base,base,1920,1080))
        assertTrue(s.startTarget(7,true)); assertFalse(s.startTarget(7,true))
        assertEquals(GpuCaptureState.Frame.REVERSED,s.frame(7,base,base,1920,1080))
        assertEquals(GpuCaptureState.Frame.ACCEPT,s.frame(7,base+1000,base+2000,1920,1080))
        assertEquals(GpuCaptureState.Frame.SOURCE_GATE,s.frame(7,base+1999,base+2000,1920,1080))
        s.cancel(); assertFalse(s.startTarget(7,true))
    }
    @Test fun `native cannot substitute thirdparty owner for source boundary BitsUT`() {
        val s=GpuCaptureState(7)
        assertFalse(s.startTarget(7,true))
        assertEquals(GpuCaptureState.Frame.NOT_STARTED,s.frame(7,base,base,1920,1080))
    }
    @Test fun `update singleflight while timer pending cancels both BitsUT`() {
        val s=GpuCaptureState(7,false); val p=CapturePacer(7)
        assertTrue(s.startTarget(7,true))
        assertEquals(GpuCaptureState.Callback.SCHEDULE,s.callback(7,base))
        repeat(1000) { assertEquals(GpuCaptureState.Callback.COALESCED,s.callback(7,base+1)) }
        assertEquals(1001L,s.claim()); assertEquals(1000L,s.unclaimed); assertFalse(s.finish())
        put(p,1001,base+1000); p.schedule(base+1000); s.cancel(); p.cancel()
        assertEquals(GpuCaptureState.Callback.CLOSED,s.callback(7,base+2000))
        assertNull(p.tick(7,base+2000)); assertFalse(s.finish())
    }
    @Test fun `rejected latch discards older pending texture PTS BitsUT`() {
        val p=CapturePacer(7); put(p,1,base); p.schedule(base); p.discard()
        assertNull(p.tick(7,base)); assertEquals(1L,p.discarded)
        assertTrue(put(p,2,base+1000)); assertNotNull(p.schedule(base+1000))
        assertEquals(base+1000,p.tick(7,base+1000)!!.timestampNs)
    }
    @Test fun `huge elapsed clock fails closed without arithmetic wrap BitsUT`() {
        val p=CapturePacer(7); step(p,1,1_000_000L)
        put(p,2,2_000_000L); p.schedule(2_000_000L)
        assertNull(p.tick(7,Long.MAX_VALUE)); assertNull(p.schedule(Long.MAX_VALUE))
    }

}
