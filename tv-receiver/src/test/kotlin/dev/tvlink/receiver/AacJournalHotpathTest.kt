package dev.tvlink.receiver

import dev.tvlink.timing.NumericJournal
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

class AacJournalHotpathTest {
    private val values = LongArray(10) { it - 5L }
    private fun rows(out: ByteArrayOutputStream): List<LongArray> = DataInputStream(out.toByteArray().inputStream()).use {
        assertEquals(0x54564c4a4e4c3031L, it.readLong()); assertEquals(1L, it.readLong())
        assertEquals(71L, it.readLong()); assertTrue(it.readLong() > 0)
        buildList { while (it.available() > 0) add(LongArray(8) { _ -> it.readLong() }) }
    }
    private fun journal(out: ByteArrayOutputStream, limit: Long = 50000, capacity: Int = 2048,
                        open: () -> java.io.OutputStream = { out }) = NumericJournal(71, limit, capacity, true, { throw AssertionError(it) }, open)
    @Test fun `contended event never waits and counts all three rows BitsUT`() {
        val out = ByteArrayOutputStream(); val j = journal(out)
        val lock = NumericJournal::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(j) as ReentrantLock
        val done = CountDownLatch(1)
        lock.lock()
        try {
            Thread { try { assertFalse(j.recordAac(135, 9, 0, values)) } finally { done.countDown() } }.start()
            assertTrue(done.await(1, TimeUnit.SECONDS))
            j.finish(10) // No blocking close, even with the ring lock held.
        } finally { lock.unlock() }
        assertTrue(j.awaitWriter(2000)); assertArrayEquals(longArrayOf(-1,10,0,3,0,0,0,0), rows(out).last())
    }
    @Test fun `partial cap and full count each refused piece BitsUT`() {
        for (cap in listOf(true, false)) {
            val out = ByteArrayOutputStream(); val release = CountDownLatch(1)
            val j = journal(out, if (cap) 2 else 50000, if (cap) 2048 else 2) {
                assertTrue(release.await(2, TimeUnit.SECONDS)); out
            }
            try {
                assertFalse(j.recordAac(135, 9, 0, values))
                assertFalse(j.recordAac(135, 9, 1, values))
                j.finish(10)
            } finally { release.countDown() }
            assertTrue(j.awaitWriter(2000)); val rs = rows(out)
            assertEquals(3, rs.size); assertEquals(4L, rs.last()[if (cap) 5 else 4])
            assertEquals(0L, rs.last()[3]); assertEquals(2L, rs.last()[2])
            assertEquals(0L, rs[0][3]); assertEquals(1L, rs[1][3]); assertEquals(9L, rs[1][1])
        }
    }
    @Test fun `writer waits for admitted event accounting only writer side BitsUT`() {
        val out = ByteArrayOutputStream(); val j = journal(out)
        val active = NumericJournal::class.java.getDeclaredField("aacActive").apply { isAccessible = true }.get(j) as AtomicLong
        // Freeze the admission boundary to exercise finish between admission and publication.
        active.incrementAndGet(); j.finish(10); j.finish(11)
        assertFalse(j.awaitWriter(30)); assertFalse(j.recordAac(135, 9, 0, values))
        active.decrementAndGet(); assertTrue(j.awaitWriter(2000))
        assertArrayEquals(longArrayOf(-1,10,0,0,0,0,0,0), rows(out).last())
    }
    @Test fun `concurrent producers conserve all rows and one footer BitsUT`() {
        val out = ByteArrayOutputStream(); val j = journal(out); val start = CountDownLatch(1)
        val workers = (0..3).map { worker -> Thread {
            start.await(); repeat(200) { j.recordAac(135, 9, (worker * 200 + it).toLong(), values) }
        }.apply { start() } }
        start.countDown(); workers.forEach { it.join(2000); assertFalse(it.isAlive) }; j.finish(10)
        assertTrue(j.awaitWriter(2000)); val rs = rows(out); val footer = rs.last()
        assertEquals(2400L, footer[2] + footer[3] + footer[4] + footer[5] + footer[6])
        assertEquals(1, rs.count { it[0] == -1L })
        rs.dropLast(1).groupBy { it[2] }.values.forEach { event ->
            assertEquals(3, event.size); assertEquals(listOf(0L,1L,2L), event.map { it[3] })
            assertEquals(0L, event.last()[6]); assertEquals(0L, event.last()[7])
        }
    }
    @Test fun `finish racing active producers never splits an admitted event BitsUT`() {
        repeat(30) {
            val out = ByteArrayOutputStream(); val j = journal(out)
            val start = CountDownLatch(1)
            val producer = Thread { start.await(); repeat(400) { j.recordAac(135,9,it.toLong(),values) } }.apply { start() }
            val closer = Thread { start.await(); j.finish(10); j.finish(11) }.apply { start() }
            start.countDown(); producer.join(2000); closer.join(2000)
            assertFalse(producer.isAlive); assertFalse(closer.isAlive); assertTrue(j.awaitWriter(2000))
            val rs = rows(out); val footer = rs.last()
            assertEquals(1,rs.count { it[0] == -1L }); assertEquals(10L,footer[1])
            assertEquals(0L,footer[2] % 3); assertEquals(0L,footer[3] % 3)
            assertEquals(0L,footer[4]+footer[5]+footer[6])
            rs.dropLast(1).groupBy { it[2] }.values.forEach { event -> assertEquals(3,event.size) }
        }
    }
}
