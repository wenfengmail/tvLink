package dev.tvlink.receiver

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class TextureSurfaceLeaseTest {
    @Test fun `admission requires every paired Debug fresh explicit condition BitsUT`() {
        for (mask in 0..15) assertEquals(mask == 15, TextureAdmission.allowed(
            mask and 1 != 0, mask and 2 != 0, mask and 4 != 0, mask and 8 != 0))
        assertEquals(1920, TextureAdmission.WIDTH); assertEquals(1080, TextureAdmission.HEIGHT)
    }
    @Test fun `half started codec retains texture until actual release BitsUT`() {
        val leases = TextureSurfaceLease(); val surface = Any(); val decoder = Any(); var freed = false
        leases.register(surface)
        assertTrue(leases.attachAttempt(surface, decoder, 1, 1))
        // start failed after attach: no ready or start-success signal is required to retain ownership.
        leases.retire(surface) { freed = true }
        assertFalse(freed); assertTrue(leases.hasLeases())
        leases.released(decoder, true)
        assertTrue(freed); assertFalse(leases.hasLeases())
    }
    @Test fun `release false and foreign acknowledgement retain lease BitsUT`() {
        val leases = TextureSurfaceLease(); val surface = Any(); val decoder = Any(); var freed = 0
        leases.register(surface); assertTrue(leases.attachAttempt(surface, decoder, 7, 2))
        leases.retire(surface) { freed++ }
        leases.released(decoder, false); leases.released(Any(), true)
        assertTrue(leases.hasLeases()); assertEquals(0, freed)
        assertFalse(leases.attachAttempt(surface, Any(), 8, 3))
    }
    @Test fun `same surface multiple codec references all require ACK BitsUT`() {
        val leases = TextureSurfaceLease(); val surface = Any(); val a = Any(); val b = Any(); var freed = 0
        leases.register(surface)
        assertTrue(leases.attachAttempt(surface, a, 1, 1)); assertTrue(leases.attachAttempt(surface, b, 1, 2))
        leases.retire(surface) { freed++ }; leases.released(a, true); assertEquals(0, freed)
        leases.released(a, true); assertEquals(0, freed)
        leases.released(b, true); assertEquals(1, freed); assertFalse(leases.hasLeases())
    }
    @Test fun `old owner callback never frees successor BitsUT`() {
        val leases = TextureSurfaceLease(); val old = Any(); val fresh = Any(); val a = Any(); val b = Any()
        var oldFreed = 0; var freshFreed = 0
        leases.register(old); leases.attachAttempt(old, a, 1, 1)
        leases.retire(old) { oldFreed++ }; leases.released(a, true)
        leases.register(fresh); leases.attachAttempt(fresh, b, 2, 2)
        leases.retire(fresh) { freshFreed++ }
        leases.released(a, true); leases.retire(old) { fail("stale completion") }
        assertEquals(1, oldFreed); assertEquals(0, freshFreed)
        assertFalse(leases.attachAttempt(old, Any(), 1, 1))
        leases.released(b, true); assertEquals(1, freshFreed)
    }
    @Test fun `no codec destroy completes exactly once BitsUT`() {
        val leases = TextureSurfaceLease(); val surface = Any(); var freed = 0
        leases.register(surface); leases.retire(surface) { freed++ }; leases.retire(surface) { freed++ }
        assertEquals(1, freed); assertFalse(leases.hasLeases())
    }
    @Test fun `retirement rejects late start and duplicate decoder BitsUT`() {
        val leases = TextureSurfaceLease(); val surface = Any(); val decoder = Any()
        leases.register(surface); assertTrue(leases.attachAttempt(surface, decoder, 1, 1))
        assertFalse(leases.attachAttempt(surface, decoder, 2, 2))
        leases.retire(surface) {}
        assertFalse(leases.attachAttempt(surface, Any(), 2, 2))
    }
    @Test fun `normal close rebind racing retirement and real ACK completes once BitsUT`() {
        repeat(30) {
            val leases = TextureSurfaceLease(); val surface = Any(); val decoder = Any(); val freed = AtomicInteger()
            leases.register(surface); leases.attachAttempt(surface, decoder, 1, 2)
            val gate = CountDownLatch(1); val done = CountDownLatch(2)
            val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
            val retire = Thread { try { gate.await(); leases.retire(surface) { freed.incrementAndGet() } } catch (e: Throwable) { errors.add(e) } finally { done.countDown() } }
            val release = Thread { try { gate.await(); leases.released(decoder, true) } catch (e: Throwable) { errors.add(e) } finally { done.countDown() } }
            retire.start(); release.start(); gate.countDown()
            assertTrue(done.await(2, TimeUnit.SECONDS)); assertTrue(errors.isEmpty())
            assertEquals(1, freed.get()); assertFalse(leases.hasLeases())
        }
    }
}
