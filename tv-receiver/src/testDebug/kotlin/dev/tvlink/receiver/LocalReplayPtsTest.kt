package dev.tvlink.receiver

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer

class LocalReplayPtsTest {
    private fun run(first: Long = 1_000_000) = LocalReplayRun().apply {
        start(9_876_543_210); bindPts(42, first)
    }
    private fun fails(block: () -> Unit) { assertThrows(Exception::class.java) { block() } }
    @Test fun singleAffineOriginPreservesRelativePtsWithoutRoundingDrift() {
        val r=run(); assertEquals(9_876_543,r.codecPts(42,6,1_000_000))
        for (i in 1..3596) {
            val original=1_000_000L+i*16_667L
            val mapped=r.codecPts(42,6L+i,original)
            assertEquals(i*16_667L,mapped-r.tvOriginUs)
            assertEquals(r.due(i*16_667_000L)-(mapped*1000L),210L)
        }
        assertEquals(9_876_543_210,r.originNs)
    }
    @Test fun cannotRebindOrResetOrigin() {
        val r=run();fails { r.bindPts(42,1_000_000) };fails { r.start(10_000_000_000) }
        assertEquals(9_876_543_210,r.originNs)
    }
    @Test fun incorrectRequestFailsClosed() { val r=run();fails { r.codecPts(43,6,1_000_000) };assertFalse(r.current()) }
    @Test fun duplicateIdFailsClosed() { val r=run();r.codecPts(42,6,1_000_000);fails {r.codecPts(42,6,1_000_001)};assertFalse(r.current()) }
    @Test fun duplicatePtsFailsClosed() { val r=run();r.codecPts(42,6,1_000_000);fails {r.codecPts(42,7,1_000_000)};assertFalse(r.current()) }
    @Test fun negativeOrWrongFirstPtsFailsClosed() {
        for (p in listOf(-1L,999_999L,1_000_001L)) { val r=run();fails {r.codecPts(42,6,p)};assertFalse(r.current()) }
    }
    @Test fun affineOverflowCannotWrapOrContinue() {
        val r=run(0);r.codecPts(42,6,0);fails {r.codecPts(42,7,Long.MAX_VALUE)};assertFalse(r.current())
    }
    @Test fun cancellationStopsMappingAndDue() {
        val r=run();r.codecPts(42,6,1_000_000);r.stop();fails {r.codecPts(42,7,1_016_667)};fails {r.due(16_667_000)}
    }
    @Test fun unboundMappingAndCancelledBindingAreRejected() {
        val r=LocalReplayRun();r.start(1000);fails {r.codecPts(42,1,0)}
        val cancelled=LocalReplayRun();cancelled.stop();fails {cancelled.bindPts(42,0)}
    }
    @Test fun exactAllOriginalAuIdsPtsFlagsDueAndPayloadAreRetained() {
        val file=listOf(File("src/debug/assets/${LocalReplayFixture.ASSET}"),File("tv-receiver/src/debug/assets/${LocalReplayFixture.ASSET}")).first {it.isFile}
        assertEquals(3597,LocalReplayFixture.validate({file.inputStream()}))
        LocalReplayFixture(file.inputStream()).use { original ->
            val r=LocalReplayRun();r.start(9_876_543_210);r.bindPts(original.request,original.firstPtsUs)
            LocalReplayFixture(file.inputStream(),r::codecPts).use { mapped ->
                var count=0
                while (true) {
                    val a=original.next() ?: break;val b=mapped.next()!!
                    assertEquals(a.frame.id,b.frame.id);assertEquals(a.frame.ptsUs,b.originalPtsUs)
                    assertEquals(a.flags,b.flags);assertEquals(a.relativeDueNs,b.relativeDueNs)
                    assertEquals(r.tvOriginUs+(a.frame.ptsUs-original.firstPtsUs),b.frame.ptsUs)
                    val old=ByteBuffer.allocate(a.frame.size);val new=ByteBuffer.allocate(b.frame.size)
                    a.frame.copyTo(old);b.frame.copyTo(new);assertArrayEquals(old.array(),new.array());count++
                }
                assertEquals(3597,count);assertNull(mapped.next())
            }
        }
    }
    private fun index() = LocalReplayCallbackIndex(longArrayOf(6,7),longArrayOf(1_000_000,1_016_667),1_000_000,9_876_543)
    @Test fun callbacksJoinMappedPtsToOriginalIdAndPts() {
        val i=index();assertTrue(i.record(9_893_210,99,true));assertEquals(1,i.count(1))
        assertEquals(7,i.ids[1]);assertEquals(1_016_667,i.originals[1]);assertEquals(0,i.errorCount)
    }
    @Test fun unknownNegativeOriginalEpochAndStaleCallbacksAreExplicitErrors() {
        for (p in listOf(-1L,1_000_000L,9_876_544L)) { val i=index();assertFalse(i.record(p,99,true));assertEquals(1,i.errorRows()[0].code) }
        val i=index();assertFalse(i.record(9_876_543,99,false));assertEquals(2,i.errorRows()[0].code)
    }
    @Test fun duplicatesAreCountedAndErrorJournalOverflowIsExplicit() {
        val i=index();assertTrue(i.record(9_876_543,99,true));assertFalse(i.record(9_876_543,100,true))
        assertEquals(2,i.count(0));assertEquals(3,i.errorRows()[0].code)
        repeat(100) {i.record(-1,101,true)};assertEquals(101,i.errorCount);assertEquals(64,i.errorRows().size)
    }
    @Test fun callbackIndexRejectsUnsortedOrOverflowMapping() {
        fails {LocalReplayCallbackIndex(longArrayOf(7,6),longArrayOf(1,2),1,10)}
        fails {LocalReplayCallbackIndex(longArrayOf(6,7),longArrayOf(1,1),1,10)}
        fails {LocalReplayCallbackIndex(longArrayOf(6,7),longArrayOf(0,Long.MAX_VALUE),0,10)}
    }
}
