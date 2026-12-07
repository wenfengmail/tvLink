package dev.tvlink.protocol
import org.junit.Assert.*
import org.junit.Test

class PcmFreshQueueTest {
    private val now=1_000_000_000L
    private fun queue(capacity: Int=1920)=PcmFreshQueue(capacity,7).also { it.reset(3) }
    private fun put(q: PcmFreshQueue, start: Long=0, bytes: Int=1920, receipt: Long=now-1,
        write: Long=now, epoch: Long=3, generation: Long=7, seq: Long=1, current: Boolean=true, offset: Int=0) =
        q.written(epoch,generation,seq,start,bytes,receipt,write,current,offset)
    private fun proof(q: PcmFreshQueue, head: Long=0, total: Long=480, epoch: Long=3,
        time: Long=now, current: Boolean=true)=q.prove(head,total,epoch,time,current)
    @Test fun positiveRelativeDriftDropsCurrentAndProtectsActuallyWrittenFreshQueue() {
        val q=queue();put(q)
        assertEquals(AudioAnchorPolicy.Action.RESET_LATE,AudioAnchorPolicy.decide(205_350_000))
        val p=proof(q,120)
        assertEquals(PcmFreshQueue.Action.DROP_LATE_KEEP_FRESH,p.action)
        assertEquals(360,p.queued);assertTrue(p.covered);assertEquals(now-1,p.oldestReceipt)
    }
    @Test fun localReceiptAgeStrictBoundary() {
        for(age in listOf(0L,79_999_999L,80_000_000L,80_000_001L)) {
            val q=queue();put(q,receipt=now-age)
            assertEquals(if(age<80_000_000)PcmFreshQueue.Action.DROP_LATE_KEEP_FRESH else PcmFreshQueue.Action.RESET_LATE,proof(q).action)
        }
    }
    @Test fun relativePolicyBoundariesAndNegativeRebaseRemainOriginal() {
        assertEquals(AudioAnchorPolicy.Action.PASS,AudioAnchorPolicy.decide(80_000_000))
        assertEquals(AudioAnchorPolicy.Action.RESET_LATE,AudioAnchorPolicy.decide(80_000_001))
        assertEquals(AudioAnchorPolicy.Action.PASS,AudioAnchorPolicy.decide(-80_000_000))
        assertEquals(AudioAnchorPolicy.Action.REBASE_NEGATIVE,AudioAnchorPolicy.decide(-80_000_001))
    }
    @Test fun everyActualPartialWriteRangeMustBeCovered() {
        val q=queue();put(q,bytes=4);put(q,start=1,bytes=1916,offset=4)
        val p=proof(q,1);assertTrue(p.covered);assertEquals(479,p.queued)
    }
    @Test fun missingSubmissionAndGapNeverProveFresh() {
        val empty=queue();assertEquals(PcmFreshQueue.Action.RESET_LATE,proof(empty).action)
        val gap=queue();put(gap,start=1);assertEquals(PcmFreshQueue.Reason.WRITE,proof(gap,total=481).reason)
    }
    @Test fun staleUnplayedRangeResetsEvenWithFreshTail() {
        val q=queue();put(q,bytes=4,receipt=now-80_000_000)
        put(q,start=1,bytes=4,seq=2)
        assertEquals(PcmFreshQueue.Reason.STALE,proof(q,total=2).reason)
    }
    @Test fun playedStaleRangeIsPrunedBeforeFreshProof() {
        val q=queue();put(q,bytes=4,receipt=now-80_000_000)
        put(q,start=1,bytes=4,seq=2)
        assertEquals(PcmFreshQueue.Action.DROP_LATE_KEEP_FRESH,proof(q,head=1,total=2).action)
    }
    @Test fun reliableEmptyTrackNeedsNoFlush() {
        val q=queue();put(q);assertEquals(PcmFreshQueue.Action.DROP_LATE_EMPTY,proof(q,480).action)
    }
    @Test fun headNegativeAheadAndRegressionAreUnknownUntilReset() {
        for(head in listOf(-1L,481L)) {
            val q=queue();put(q);assertEquals(PcmFreshQueue.Reason.HEAD,proof(q,head).reason)
        }
        val q=queue();put(q);proof(q,20)
        assertEquals(PcmFreshQueue.Reason.HEAD,proof(q,19).reason)
        assertEquals(PcmFreshQueue.Action.RESET_LATE,proof(q,21).action)
        q.reset(4);assertEquals(PcmFreshQueue.Action.DROP_LATE_EMPTY,proof(q,0,0,4).action)
    }
    @Test fun unsignedWrapMustUseActualExtendedHeadNotNegativeRaw() {
        val e=AudioPlaybackEpoch();e.submit(0x100000010L)
        assertEquals(0xfffffff0L,e.head(-16));assertEquals(0x100000008L,e.head(8))
        val q=queue();put(q)
        assertEquals(PcmFreshQueue.Action.RESET_LATE,proof(q,e.head(8)).action)
    }
    @Test fun extendedUnsignedWrapCanCoverExactFreshPendingRanges() {
        val base=0xfffffff0L
        val q=queue()
        // Inject a long-running empty epoch, avoiding millions of unrelated writes in this boundary test.
        for(name in listOf("submitted","lastHead")) {
            val field=q.javaClass.getDeclaredField(name);field.isAccessible=true;field.setLong(q,base)
        }
        val e=AudioPlaybackEpoch();e.submit(base);assertEquals(base,e.head(-16))
        put(q,start=base);e.submit(480)
        val head=e.head(8);assertEquals(0x100000008L,head)
        val p=proof(q,head,base+480)
        assertEquals(PcmFreshQueue.Action.DROP_LATE_KEEP_FRESH,p.action);assertEquals(456,p.queued)
    }
    @Test fun exactFixedCapacityCoversEveryOneFrameWriteThenFailsClosed() {
        val q=queue()
        for(i in 0 until 128)put(q,start=i.toLong(),bytes=4,offset=i*4)
        val p=proof(q,total=128);assertTrue(p.covered);assertEquals(128,p.ranges)
        put(q,start=128,bytes=4,offset=512)
        assertEquals(PcmFreshQueue.Reason.FULL,proof(q,total=129).reason)
    }
    @Test fun epochMismatchNeverCoversOldTrack() {
        val q=queue();put(q);assertEquals(PcmFreshQueue.Reason.EPOCH,proof(q,epoch=4).reason)
    }
    @Test fun cancelAndGenerationMismatchFailClosed() {
        val q=queue();put(q);assertEquals(PcmFreshQueue.Reason.CURRENT,proof(q,current=false).reason)
        val old=queue();put(old,generation=6);assertEquals(PcmFreshQueue.Reason.CURRENT,proof(old).reason)
    }
    @Test fun nonAlignedActualWriteFailsClosed() {
        val q=queue();put(q,bytes=3);assertEquals(PcmFreshQueue.Reason.WRITE,proof(q,total=0).reason)
    }
    @Test fun fixedMetadataFullDoesNotCreateAudioBuffer() {
        val q=queue(1);put(q,bytes=4);put(q,start=1,bytes=4,seq=2)
        assertEquals(1,q.capacity);assertEquals(128,queue(Int.MAX_VALUE).capacity)
        assertEquals(PcmFreshQueue.Reason.FULL,proof(q,total=2).reason)
    }
    @Test fun fullRingCanReuseOnlyPlayedSlots() {
        val q=queue(1);put(q,bytes=4);q.prune(1,1,3)
        put(q,start=1,bytes=4,seq=2)
        assertEquals(PcmFreshQueue.Action.DROP_LATE_KEEP_FRESH,proof(q,1,2).action)
    }
    @Test fun reversedReceiptOrWriteClockIsUnknown() {
        for(pair in listOf((now+1) to now,(now-1) to (now-2))) {
            val q=queue();put(q,receipt=pair.first,write=pair.second)
            assertEquals(PcmFreshQueue.Reason.CLOCK,proof(q).reason)
        }
        val q=queue();put(q);assertEquals(PcmFreshQueue.Reason.CLOCK,proof(q,time=now-2).reason)
    }
    @Test fun replaySequenceOrReceiptMismatchFailsClosed() {
        val q=queue();put(q,bytes=4,seq=2);put(q,start=1,bytes=4,seq=1)
        assertEquals(PcmFreshQueue.Reason.REPLAY,proof(q,total=2).reason)
        val r=queue();put(r,bytes=4);put(r,start=1,bytes=4,receipt=now-2,offset=4)
        assertEquals(PcmFreshQueue.Reason.REPLAY,proof(r,total=2).reason)
    }
    @Test fun duplicateChunkOffsetIsReplayEvenWithMatchingReceipt() {
        val q=queue();put(q,bytes=4);put(q,start=1,bytes=4)
        assertEquals(PcmFreshQueue.Reason.REPLAY,proof(q,total=2).reason)
    }
    @Test fun closeClearsMetadataAndRejectsReuseAfterCancellation() {
        val q=queue();put(q);q.close();q.reset(4)
        val p=proof(q,0,0,4);assertEquals(0,p.ranges)
        assertEquals(PcmFreshQueue.Reason.CURRENT,p.reason)
        put(q,epoch=4);assertEquals(PcmFreshQueue.Action.RESET_LATE,proof(q,epoch=4).action)
    }
    @Test fun partialWriteWithCancelledOwnerNeverClaimsFresh() {
        val q=queue();put(q,bytes=4,current=false)
        assertEquals(PcmFreshQueue.Reason.CURRENT,proof(q,total=1).reason)
    }
    @Test fun writeTimestampRegressionFailsClosed() {
        val q=queue();put(q,bytes=4,write=now+2)
        put(q,start=1,bytes=4,seq=2,write=now+1)
        assertEquals(PcmFreshQueue.Reason.CLOCK,proof(q,total=2,time=now+3).reason)
    }
    @Test fun confirmedResetClearsAllMetadata() {
        val q=queue();put(q);q.reset(4)
        val p=proof(q,0,0,4);assertEquals(0,p.ranges);assertEquals(-1,p.oldestReceipt)
        put(q,epoch=4);assertEquals(PcmFreshQueue.Action.DROP_LATE_KEEP_FRESH,proof(q,epoch=4).action)
    }
}
