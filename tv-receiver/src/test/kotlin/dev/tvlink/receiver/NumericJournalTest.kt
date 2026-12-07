package dev.tvlink.receiver

import dev.tvlink.timing.NumericJournal
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class NumericJournalTest {
    @Test fun `blocked sink never waits on producers and full slots do not overwrite BitsUT`() {
        val stream = ByteArrayOutputStream()
        val open = CountDownLatch(1)
        val journal = NumericJournal(1, 12, capacity = 2, onFailure = { throw AssertionError(it) }) {
            check(open.await(5, TimeUnit.SECONDS)); stream
        }
        try {
            assertTrue(journal.record(2, 101, 11, 700))
            assertTrue(journal.record(2, 102, 12, 800))
            assertFalse(journal.record(2, 103, 13, 900))
            journal.finish(105)
            assertFalse(journal.record(2, 106, 14, 1000))
            journal.finish(107)
        } finally { open.countDown() }
        assertTrue(journal.awaitWriter(2000))
        val rows = rows(stream)
        assertEquals(listOf(11L, 12L), rows.dropLast(1).map { it[2] })
        assertEquals(listOf(700L, 800L), rows.dropLast(1).map { it[3] })
        assertArrayEquals(longArrayOf(-1, 105, 2, 0, 1, 0, 1, 0), rows.last())
    }

    @Test fun `file cap rejects row without affecting terminal record BitsUT`() {
        val stream = ByteArrayOutputStream()
        val open = CountDownLatch(1)
        val journal = NumericJournal(1, 1, onFailure = { throw AssertionError(it) }) {
            check(open.await(5, TimeUnit.SECONDS)); stream
        }
        try {
            assertTrue(journal.record(1, 11, 37))
            assertFalse(journal.record(2, 12, 41))
            journal.finish(13)
        } finally { open.countDown() }
        assertTrue(journal.awaitWriter(2000))
        val rows = rows(stream)
        assertEquals(37, rows.first()[2])
        assertArrayEquals(longArrayOf(-1, 13, 1, 0, 0, 1, 0, 0), rows.last())
    }

    @Test fun `concurrent producers retain whole rows and account for every rejected row BitsUT`() {
        val stream = ByteArrayOutputStream()
        val start = CountDownLatch(1)
        val open = CountDownLatch(1)
        val journal = NumericJournal(1, 4000, capacity = 4000, onFailure = { throw AssertionError(it) }) {
            check(open.await(5, TimeUnit.SECONDS)); stream
        }
        try {
            val workers = (0..3).map { worker -> thread {
                check(start.await(2, TimeUnit.SECONDS))
                repeat(1000) { i -> journal.record(2, i.toLong(), worker * 1000L + i, -i.toLong(), 7, 8, 9, 10) }
            } }
            start.countDown()
            for (worker in workers) {
                worker.join(2000)
                assertFalse(worker.isAlive)
            }
            journal.finish(10_000)
        } finally { open.countDown() }
        assertTrue(journal.awaitWriter(2000))
        val rows = rows(stream)
        val data = rows.dropLast(1)
        val foot = rows.last()
        assertTrue(data.isNotEmpty())
        assertEquals(data.size, data.map { it[2] }.toSet().size)
        assertTrue(data.all { r -> r[0] == 2L && r[2] in 0..3999 && r[1] == r[2] % 1000 &&
            r[3] == -r[1] && r.drop(4) == listOf(7L, 8L, 9L, 10L) })
        assertEquals(data.size.toLong(), foot[2])
        assertEquals(4000L, foot[2] + foot[3])
        assertArrayEquals(longArrayOf(0, 0, 0, 0), foot.copyOfRange(4, 8))
    }

    @Test fun `writer wrap keeps ordering once a batch is drained BitsUT`() {
        val stream = ByteArrayOutputStream()
        val copied = CountDownLatch(1)
        val journal = NumericJournal(1, 8, capacity = 2, onFailure = { throw AssertionError(it) }) {
            object : OutputStream() {
                override fun write(value: Int) { stream.write(value) }
                override fun flush() {
                    if (stream.size() == 32 + 2 * 64) copied.countDown()
                }
            }
        }
        assertTrue(journal.record(1, 101, 11))
        assertTrue(journal.record(1, 102, 12))
        assertTrue(copied.await(2, TimeUnit.SECONDS))
        assertTrue(journal.record(1, 103, 13))
        assertTrue(journal.record(1, 104, 14))
        journal.finish(105)
        assertTrue(journal.awaitWriter(2000))
        val output = rows(stream)
        assertEquals(listOf(11L, 12L, 13L, 14L), output.dropLast(1).map { it[2] })
        assertArrayEquals(longArrayOf(-1, 105, 4, 0, 0, 0, 0, 0), output.last())
    }

    @Test fun `sink failure is contained on writer and disables producers BitsUT`() {
        val failed = CountDownLatch(1)
        val journal = NumericJournal(1, 12, onFailure = { if (it is IOException) failed.countDown() }) {
            throw IOException("disk unavailable")
        }
        assertTrue(failed.await(2, TimeUnit.SECONDS))
        assertFalse(journal.record(1, 12))
        journal.finish(13)
        assertTrue(journal.awaitWriter(2000))
    }

    private fun rows(stream: ByteArrayOutputStream) = DataInputStream(stream.toByteArray().inputStream()).use { input ->
        assertEquals(0x54564c4a4e4c3031L, input.readLong())
        assertEquals(1L, input.readLong())
        assertEquals(1L, input.readLong())
        assertTrue(input.readLong() > 0)
        buildList { while (input.available() > 0) add(LongArray(8) { input.readLong() }) }
    }
}
