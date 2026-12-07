package dev.tvlink.phone

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SessionWifiLeaseTest {
    private class Fake : SessionWifiLease.Backend {
        var acquisitions = 0; var releases = 0; var held = false; var fail = false
        override fun acquire() { acquisitions++; held = true; if (fail) throw IllegalStateException() }
        override fun release() { releases++; held = false }
        override fun held() = held
    }
    private val valid = SessionWifiLease.Gate(true, true, true, true, true, false, 36)
    private fun rejected(g: SessionWifiLease.Gate) {
        val b = Fake(); assertNull(SessionWifiLease(b).acquire(g)); assertEquals(0, b.acquisitions)
    }
    @Test fun explicitFalse() = rejected(valid.copy(explicit = false))
    @Test fun releaseBuild() = rejected(valid.copy(debug = false))
    @Test fun unauthenticated() = rejected(valid.copy(authenticated = false))
    @Test fun revoked() = rejected(valid.copy(authorized = false))
    @Test fun ethernetOrUsb() = rejected(valid.copy(wifi = false))
    @Test fun vpnRejected() = rejected(valid.copy(vpn = true))
    @Test fun api28Rejected() = rejected(valid.copy(sdk = 28))
    @Test fun api29Accepted() { val b = Fake(); assertEquals(0, SessionWifiLease(b).acquire(valid.copy(sdk = 29))!!.acquireRc) }
    @Test fun closeFirst() { val b = Fake(); val l = SessionWifiLease(b); l.close(); assertNull(l.acquire(valid)); assertFalse(b.held) }
    @Test fun oneAcquireAndIdempotentClose() {
        val b = Fake(); val l = SessionWifiLease(b); l.acquire(valid); assertNull(l.acquire(valid))
        assertEquals(1, l.close()!!.closeReleased); assertNull(l.close()); assertEquals(1, b.acquisitions); assertEquals(1, b.releases)
    }
    @Test fun exceptionCleansPartialAcquire() {
        val b = Fake(); b.fail = true; val l = SessionWifiLease(b)
        assertEquals(1, l.acquire(valid)!!.acquireRc); assertFalse(b.held); l.close(); assertEquals(1, b.releases)
    }
    @Test fun revocationDuringAcquireReleases() {
        val b = Fake(); val l = SessionWifiLease(b); var checks = 0
        l.acquire(valid) { ++checks == 1 }; assertFalse(b.held)
    }
    @Test fun releaseFailureIsReportedWithoutClaimingCleanup() {
        val l = SessionWifiLease(object : SessionWifiLease.Backend {
            override fun acquire() { }
            override fun release() { throw IllegalStateException() }
            override fun held() = true
        })
        l.acquire(valid)
        val result = l.close()!!
        assertEquals(0, result.closeReleased); assertEquals(1, result.held); assertEquals(1, result.acquireRc)
    }
    @Test fun concurrentCloseCannotLeaveHeldLock() {
        val entered = CountDownLatch(1); val finish = CountDownLatch(1); val closing = CountDownLatch(1)
        var held = false
        val l = SessionWifiLease(object : SessionWifiLease.Backend {
            override fun acquire() { entered.countDown(); check(finish.await(2, TimeUnit.SECONDS)); held = true }
            override fun release() { held = false }
            override fun held() = held
        })
        val acquiring = Thread { l.acquire(valid) }; acquiring.start(); assertTrue(entered.await(2, TimeUnit.SECONDS))
        val closer = Thread { closing.countDown(); l.close() }; closer.start(); assertTrue(closing.await(2, TimeUnit.SECONDS))
        finish.countDown(); acquiring.join(2000); closer.join(2000)
        assertFalse(acquiring.isAlive); assertFalse(closer.isAlive); assertFalse(held); assertNull(l.acquire(valid))
    }
}
