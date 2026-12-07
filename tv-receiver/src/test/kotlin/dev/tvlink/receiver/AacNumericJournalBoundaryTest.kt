package dev.tvlink.receiver

import dev.tvlink.diagnostics.AacNumericJournal
import dev.tvlink.timing.NumericJournal
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.lang.reflect.Modifier
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AacNumericJournalBoundaryTest {
    private fun directory(): File = File(System.getProperty("java.io.tmpdir"), "aac-hotpath-${System.nanoTime()}").apply { mkdirs() }
    @Test fun `event does not wait on outer monitor and binary remains original BitsUT`() {
        val dir = directory(); val j = AacNumericJournal(dir, 7, 8)
        val done = CountDownLatch(1)
        assertFalse(Modifier.isSynchronized(AacNumericJournal::class.java.getDeclaredMethod("event", String::class.java, LongArray::class.java).modifiers))
        synchronized(j) {
            Thread { try { j.event("raw_codec_output", LongArray(10) { it - 5L }) } finally { done.countDown() } }.start()
            assertTrue(done.await(1, TimeUnit.SECONDS))
        }
        assertTrue(j.closeAndAwait(2000))
        DataInputStream(File(dir,"aac.v1.bin").inputStream()).use { input ->
            assertEquals(0x54564c4a4e4c3031L,input.readLong()); assertEquals(1L,input.readLong())
            assertEquals(71L,input.readLong()); assertEquals(50000L,input.readLong())
            val rs = buildList { while (input.available() > 0) add(LongArray(8) { input.readLong() }) }
            assertEquals(5,rs.size); assertEquals(60_000_000_000L,rs[0][4])
            assertEquals(listOf(0L,1L,2L),rs.subList(1,4).map { it[3] })
            assertEquals(1,rs.subList(1,4).map { it[1] }.distinct().size)
            assertArrayEquals(longArrayOf(135,rs[3][1],0,2,3,4,0,0),rs[3])
            assertEquals(4L,rs.last()[2]); assertEquals(0L,rs.last().slice(3..6).sum())
        }
    }
    @Test fun `elapsed sixty second boundary ignores events and close budget is capped BitsUT`() {
        val dir = directory(); val j = AacNumericJournal(dir,7,8)
        AacNumericJournal::class.java.getDeclaredField("start").apply { isAccessible = true }.setLong(j,System.nanoTime()-60_000_000_000L)
        j.event("raw_codec_output",LongArray(10)); assertTrue(j.closeAndAwait(2000))
        j.event("raw_codec_output",LongArray(10))
        assertEquals(32L+2*64L,File(dir,"aac.v1.bin").length())
        assertFalse(j.closeAndAwait(0))
    }
    @Test fun `writer failure disables AAC without producer exception BitsUT`() {
        val failure = CountDownLatch(1)
        val j = NumericJournal(71,50000,2048,true,{ failure.countDown() }) { throw java.io.IOException("test") }
        assertTrue(failure.await(2,TimeUnit.SECONDS))
        assertFalse(j.recordAac(135,9,0,LongArray(10))); j.finish(10); assertTrue(j.awaitWriter(2000))
    }
    @Test fun `closeAndAwait cannot extend original two second writer budget BitsUT`() {
        val j = AacNumericJournal(directory(),7,8)
        val field = AacNumericJournal::class.java.getDeclaredField("journal").apply { isAccessible = true }
        val original = field.get(j) as NumericJournal
        original.finish(System.nanoTime()); assertTrue(original.awaitWriter(2000))
        val release = CountDownLatch(1)
        val blocked = NumericJournal(71,50000,2048,true,{ throw AssertionError(it) }) {
            assertTrue(release.await(5,TimeUnit.SECONDS)); java.io.ByteArrayOutputStream()
        }
        field.set(j,blocked)
        val start = System.nanoTime()
        try {
            assertFalse(j.closeAndAwait(10000))
            val elapsedMs = (System.nanoTime()-start)/1_000_000
            assertTrue("elapsed=$elapsedMs",elapsedMs in 1800..2300)
        } finally { release.countDown() }
        assertTrue(j.closeAndAwait(2000))
    }
}
