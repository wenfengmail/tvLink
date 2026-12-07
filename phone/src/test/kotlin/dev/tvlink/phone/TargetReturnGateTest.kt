package dev.tvlink.phone

import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TargetReturnGateTest {
    @Test fun `failed authenticated write cannot publish wall success BitsUT`() {
        val gate = TargetReturnGate()
        assertThrows(SocketTimeoutException::class.java) {
            gate.complete({ true }, { throw SocketTimeoutException() }, { fail("failed RETURN published success") })
        }
        gate.complete({ false }, { fail("old target wrote RETURN") }, { fail("old target published wall") })
    }

    @Test(timeout = 5000) fun `next launch cannot overtake committed return publication BitsUT`() {
        val gate = TargetReturnGate()
        val started = CountDownLatch(1)
        val queued = CountDownLatch(1)
        val release = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        val workers = Executors.newFixedThreadPool(2)
        try {
            val returning = workers.submit {
                gate.complete({ true }, {
                    started.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                    events += "return written"
                }, { events += "wall published" })
            }
            assertTrue(started.await(1, TimeUnit.SECONDS))
            val launching = workers.submit {
                queued.countDown()
                gate.launch { events += "next launch" }
            }
            assertTrue(queued.await(1, TimeUnit.SECONDS))
            assertTrue(events.isEmpty())
            release.countDown()
            returning.get(1, TimeUnit.SECONDS)
            launching.get(1, TimeUnit.SECONDS)
            assertEquals(listOf("return written", "wall published", "next launch"), events.toList())
        } finally {
            release.countDown()
            workers.shutdownNow()
        }
    }
}
