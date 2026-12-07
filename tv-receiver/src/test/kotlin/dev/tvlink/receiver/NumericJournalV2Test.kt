package dev.tvlink.receiver

import dev.tvlink.timing.NumericJournalV2
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.FileAlreadyExistsException
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NumericJournalV2Test {
    @get:Rule val tmp = TemporaryFolder()

    @Test(timeout = 15_000) fun `independent producers and running writer keep whole ordered rows across wraps BitsUT`() {
        val sink = ByteArrayOutputStream()
        val flushes = Array(8) { CountDownLatch(1) }
        val wave = CyclicBarrier(3)
        val fault = AtomicReference<Exception>()
        val journal = NumericJournalV2(600, intArrayOf(35, 37, 2), fault::set) {
            object : OutputStream() {
                override fun write(value: Int) { sink.write(value) }
                override fun flush() {
                    for (i in flushes.indices) if (sink.size() >= 32 + (i + 1) * 64 * 64) flushes[i].countDown()
                }
            }
        }
        try {
            val workers = listOf(journal.receiver to 2L, journal.owner to 5L).map { (producer, kind) ->
                launch {
                    repeat(8) { round ->
                        meet(wave)
                        repeat(32) { i ->
                            val seq = round * 32L + i + 1
                            assertTrue(producer.row(kind, -seq, seq, 2 * seq, 3 * seq, 4 * seq, 5 * seq, 6 * seq))
                        }
                        meet(wave)
                    }
                }
            }
            for (flushed in flushes) {
                meet(wave)
                meet(wave)
                await(flushed)
            }
            workers.forEach { it.get(4, SECONDS) }
            assertTrue(journal.control.row(14, 999))
        } finally { journal.finish(1000) }
        assertTrue(journal.awaitWriter(4000))
        assertNull(fault.get())
        val trace = read(sink.toByteArray(), 600)
        for ((lane, kind) in listOf(0L to 2L, 1L to 5L)) {
            val rows = trace.data.filter { (it[0] shr 8) and 255 == lane }
            assertEquals(256, rows.size)
            rows.forEachIndexed { i, r ->
                val seq = i + 1L
                assertArrayEquals(longArrayOf(seq shl 16 or (lane shl 8) or kind, -seq, seq,
                    2 * seq, 3 * seq, 4 * seq, 5 * seq, 6 * seq), r)
            }
        }
        assertArrayEquals(longArrayOf(-1, 1000, 513, 0, 0, 0, 0, 0), trace.footer)
        assertLane(trace, 0, 256); assertLane(trace, 1, 256); assertLane(trace, 2, 1)
    }

    @Test(timeout = 12_000) fun `slow sink isolates full lanes and accounts late rows during stop BitsUT`() {
        val sink = ByteArrayOutputStream()
        val blocked = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val fault = AtomicReference<Exception>()
        val journal = NumericJournalV2(20, intArrayOf(1, 2, 1), fault::set) {
            object : OutputStream() {
                override fun write(value: Int) { sink.write(value) }
                override fun flush() { blocked.countDown(); await(resume) }
            }
        }
        try {
            await(blocked)
            val race = CyclicBarrier(3)
            val rx = launch {
                assertTrue(journal.receiver.row(2, 10, 11))
                assertFalse(journal.receiver.row(2, 12, 13))
                meet(race)
                assertFalse(journal.receiver.row(2, 15, 16))
            }
            val owner = launch {
                assertTrue(journal.owner.row(5, 21, 22))
                meet(race)
                journal.owner.row(5, 23, 24)
            }
            meet(race)
            journal.finish(30)
            journal.finish(40)
            assertFalse(journal.control.row(14, 41))
            rx.get(4, SECONDS)
            val ownerAccepted = owner.get(4, SECONDS)
            assertFalse(journal.awaitWriter(20))
            resume.countDown()
            assertTrue(journal.awaitWriter(4000))
            assertNull(fault.get())
            val trace = read(sink.toByteArray(), 20)
            val n = if (ownerAccepted) 2L else 1L
            val ownerLate = 2 - n
            val rxFull = trace.lanes[0][4]
            assertTrue(rxFull in 1..2)
            val rxLate = 2 - rxFull
            assertLane(trace, 0, 1, full = rxFull, late = rxLate)
            assertLane(trace, 1, n, late = ownerLate)
            assertLane(trace, 2, 0, late = 1)
            assertEquals(if (ownerAccepted) listOf(11L, 22L, 24L) else listOf(11L, 22L), trace.data.map { it[2] })
            assertArrayEquals(longArrayOf(-1, 30, 1 + n, 0, rxFull, 0, rxLate + ownerLate + 1, 0), trace.footer)
            val sealed = sink.toByteArray()
            assertFalse(journal.owner.row(5, 42))
            journal.finish(43)
            assertArrayEquals(sealed, sink.toByteArray())
        } finally {
            journal.finish(30)
            resume.countDown()
        }
    }

    @Test(timeout = 12_000) fun `aggregate cap admits no more than its budget under concurrent reservation BitsUT`() {
        val sink = ByteArrayOutputStream()
        val open = CountDownLatch(1)
        val start = CyclicBarrier(3)
        val fault = AtomicReference<Exception>()
        val journal = NumericJournalV2(3, intArrayOf(6, 6, 1), fault::set) { await(open); sink }
        val workers = listOf(journal.receiver to 2L, journal.owner to 5L).map { (producer, kind) ->
            launch { meet(start); (1L..6L).count { producer.row(kind, it, it) } }
        }
        val admitted = try {
            meet(start)
            workers.map { it.get(4, SECONDS) }
        } finally {
            journal.finish(10)
            open.countDown()
        }
        assertTrue(journal.awaitWriter(4000))
        assertNull(fault.get())
        assertEquals(3, admitted.sum())
        val trace = read(sink.toByteArray(), 3)
        assertEquals(32 + (3 + 4) * 64, sink.size())
        for ((lane, n) in admitted.withIndex()) assertLane(trace, lane, n.toLong(), cap = 6L - n)
        assertLane(trace, 2, 0)
        assertArrayEquals(longArrayOf(-1, 10, 3, 0, 0, 9, 0, 0), trace.footer)
    }

    @Test(timeout = 12_000) fun `partial write is not retried on close and never commits BitsUT`() {
        val sink = ByteArrayOutputStream()
        val resume = CountDownLatch(1)
        val writes = AtomicInteger()
        val commits = AtomicInteger()
        val fault = AtomicReference<Exception>()
        val journal = NumericJournalV2(onFailure = fault::set, commit = { commits.incrementAndGet() }) {
            await(resume)
            object : OutputStream() {
                override fun write(value: Int) = error("Expected buffered write")
                override fun write(bytes: ByteArray, offset: Int, size: Int) {
                    writes.incrementAndGet()
                    sink.write(bytes, offset, minOf(size, 43))
                    throw IOException("partial write")
                }
            }
        }
        try { assertTrue(journal.receiver.row(1, 1)) } finally { journal.finish(2); resume.countDown() }
        assertTrue(journal.awaitWriter(4000))
        assertEquals(1, writes.get())
        assertEquals(43, sink.size())
        assertEquals("partial write", fault.get()?.message)
        assertEquals(0, commits.get())
        assertFalse(journal.owner.row(5, 3))
    }

    @Test(timeout = 12_000) fun `close failure after full footer never commits BitsUT`() {
        val sink = ByteArrayOutputStream()
        val fault = AtomicReference<Exception>()
        val commits = AtomicInteger()
        val journal = NumericJournalV2(onFailure = fault::set, commit = { commits.incrementAndGet() }) {
            object : OutputStream() {
                override fun write(value: Int) { sink.write(value) }
                override fun close() { throw IOException("close failed") }
            }
        }
        try { assertTrue(journal.receiver.row(1, 10)) } finally { journal.finish(20) }
        assertTrue(journal.awaitWriter(4000))
        assertArrayEquals(longArrayOf(-1, 20, 1, 0, 0, 0, 0, 0), read(sink.toByteArray(), 131_072).footer)
        assertEquals("close failed", fault.get()?.message)
        assertEquals(0, commits.get())
    }

    @Test(timeout = 12_000) fun `exclusive staging commits a new file and preserves old v1 and v2 files BitsUT`() {
        val dir = tmp.newFolder()
        val old = dir.resolve("timing.v1.bin").apply { writeText("original") }
        val partial = dir.resolve("timing.v2.bin.part")
        val complete = dir.resolve("timing.v2.bin")
        val fault = AtomicReference<Exception>()
        val first = NumericJournalV2.inDirectory(dir, fault::set)
        try { assertTrue(first.receiver.row(1, 10)) } finally { first.finish(20) }
        assertTrue(first.awaitWriter(4000))
        assertNull(fault.get())
        assertFalse(partial.exists())
        val bytes = complete.readBytes()
        assertArrayEquals(longArrayOf(-1, 20, 1, 0, 0, 0, 0, 0), read(bytes, 131_072).footer)
        val second = NumericJournalV2.inDirectory(dir, fault::set)
        second.finish(40)
        assertTrue(second.awaitWriter(4000))
        assertTrue(fault.get() is FileAlreadyExistsException)
        assertArrayEquals(bytes, complete.readBytes())
        val preservedPart = partial.readBytes()
        val third = NumericJournalV2.inDirectory(dir, fault::set)
        third.finish(50)
        assertTrue(third.awaitWriter(4000))
        assertTrue(fault.get() is FileAlreadyExistsException)
        assertEquals("original", old.readText())
        assertArrayEquals(bytes, complete.readBytes())
        assertArrayEquals(preservedPart, partial.readBytes())
    }

    private fun await(latch: CountDownLatch) = check(latch.await(4, SECONDS)) { "Timed out waiting for latch" }
    private fun meet(barrier: CyclicBarrier) { barrier.await(4, SECONDS) }
    private fun <T> launch(action: () -> T) = FutureTask(Callable { action() }).also { task ->
        thread(isDaemon = true) { task.run() }
    }

    private class Trace(val data: List<LongArray>, val lanes: List<LongArray>, val footer: LongArray)

    private fun read(bytes: ByteArray, limit: Long) = DataInputStream(bytes.inputStream()).use { input ->
        assertEquals(0x54564c4a4e4c3032L, input.readLong())
        assertEquals(2L, input.readLong())
        assertEquals(1L, input.readLong())
        assertEquals(limit, input.readLong())
        assertEquals(0, input.available() % 64)
        val all = List(input.available() / 64) { LongArray(8) { input.readLong() } }
        Trace(all.dropLast(4), all.takeLast(4).dropLast(1), all.last())
    }

    private fun assertLane(trace: Trace, lane: Int, n: Long, full: Long = 0, cap: Long = 0, late: Long = 0) {
        assertArrayEquals(longArrayOf(-2, lane.toLong(), n, 0, full, cap, late, 0), trace.lanes[lane])
    }
}
