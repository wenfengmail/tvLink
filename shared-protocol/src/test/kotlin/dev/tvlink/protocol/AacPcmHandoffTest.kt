package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Pure boundaries only; sinks and acknowledgements do not prove actual Android release/playback. */
class AacPcmHandoffTest {
    @Test fun blockedTrackSinkDoesNotHoldCodecHandoffLock() {
        val q=AacPcmHandoff {1};q.reserve(0,0);q.transfer(0,ByteArray(4))
        val entered=CountDownLatch(1);val leave=CountDownLatch(1);val transferred=CountDownLatch(1)
        val failure=java.util.concurrent.atomic.AtomicReference<Throwable>()
        val writer=Thread {
            val lease=q.claim()!!
            try { q.write(lease,0,{true}) { _,_,_->entered.countDown();check(leave.await(2,TimeUnit.SECONDS));4 } }
            catch(e:Throwable){failure.set(e)} finally {q.release(lease)}
        }
        writer.start();assertTrue(entered.await(1,TimeUnit.SECONDS))
        val codec=Thread {
            try {check(q.reserve(1,0));check(q.transfer(1,ByteArray(4)));transferred.countDown()}
            catch(e:Throwable){failure.set(e)}
        }
        codec.start()
        try {assertTrue(transferred.await(1,TimeUnit.SECONDS))} finally {leave.countDown()}
        writer.join(1000);codec.join(1000);assertFalse(writer.isAlive);assertFalse(codec.isAlive);assertNull(failure.get());q.close()
    }
    @Test fun pendingReadyAndInflightShareExactlyThreeSlots() {
        val q = AacPcmHandoff { 1 }
        repeat(3) { assertTrue(q.reserve(it.toLong(), 0)) }
        assertFalse(q.reserve(3, 0))
        assertTrue(q.transfer(0, byteArrayOf(1,2,3,4)))
        val lease = q.claim()!!
        assertEquals(3, q.occupied()); assertFalse(q.reserve(3, 0))
        q.release(lease); assertTrue(q.reserve(3,0)); assertEquals(3, q.occupied())
    }
    @Test fun transferredBytesSurviveCodecArrayZeroAndAreZeroedOnRelease() {
        val q = AacPcmHandoff { 1 }; q.reserve(42,0)
        val codecCopy = byteArrayOf(1,2,3,4); q.transfer(42,codecCopy); codecCopy.fill(0)
        val lease = q.claim()!!; var observed: ByteArray? = null
        assertEquals(4, q.write(lease,0,{true}) { b, at, size -> observed=b; assertEquals(0,at); assertEquals(4,size); assertEquals(1,b[0].toInt()); 4 })
        q.release(lease); assertTrue(observed!!.all { it == 0.toByte() }); assertEquals(0,q.occupied())
    }
    @Test fun exactReceiptDeadlineDiscardsReadyOutputWithoutReanchoring() {
        var now=80_000_010L; val q=AacPcmHandoff {now}; q.reserve(1,10)
        assertFalse(q.transfer(1,ByteArray(4))); assertEquals(0,q.occupied())
        now=80_000_009; q.reserve(2,10); assertTrue(q.transfer(2,ByteArray(4)))
        val lease=q.claim()!!; now++
        assertNull(q.write(lease,0,{true}) { _,_,_->error("aged write") }); q.release(lease)
    }
    @Test fun partialWriteCannotResetReceiptAndFinallyClearsLease() {
        var now=1L; val q=AacPcmHandoff {now}; q.reserve(0,0); q.transfer(0,ByteArray(8){7})
        val lease=q.claim()!!; var bytes:ByteArray?=null
        try {
            assertEquals(4,q.write(lease,0,{true}) { b,_,_->bytes=b;4 })
            now=80_000_000
            assertNull(q.write(lease,4,{true}) { _,_,_->error("late partial") })
            assertEquals(1,q.occupied())
        } finally { q.release(lease) }
        assertTrue(bytes!!.all {it==0.toByte()}); assertEquals(0,q.occupied())
    }
    @Test fun cancelClearsQueuedButKeepsInflightUntilOwnerReleases() {
        val q=AacPcmHandoff {1}; repeat(2){ q.reserve(it.toLong(),0);q.transfer(it.toLong(),ByteArray(4){9}) }
        val lease=q.claim()!!; q.close()
        assertNull(q.claim()); assertFalse(q.reserve(2,0)); assertEquals(1,q.occupied())
        assertNull(q.write(lease,0,{true}) { _,_,_->error("cancelled write") })
        q.release(lease); assertEquals(0,q.occupied())
    }
    @Test fun closeBeforeTransferOrClaimNeverExposesOldBytes() {
        val q=AacPcmHandoff {1}; q.reserve(0,0); q.close()
        assertFalse(q.transfer(0,ByteArray(4){7})); assertNull(q.claim()); assertEquals(0,q.occupied())
    }
    @Test fun sinkExceptionStillAllowsFinallyZeroAndRelease() {
        val q=AacPcmHandoff {1}; q.reserve(0,0);q.transfer(0,ByteArray(4){3});val lease=q.claim()!!
        var b:ByteArray?=null
        assertThrows(IllegalStateException::class.java) {
            try { q.write(lease,0,{true}) { bytes,_,_->b=bytes;error("sink") } }
            finally { q.release(lease) }
        }
        assertTrue(b!!.all {it==0.toByte()});assertEquals(0,q.occupied())
    }
    @Test fun revokedCurrentAndReversedClockNeverCallSink() {
        var now=11L;val q=AacPcmHandoff {now};q.reserve(0,10);q.transfer(0,ByteArray(4));val lease=q.claim()!!
        assertNull(q.write(lease,0,{false}) { _,_,_->error("revoked") })
        now=9;assertNull(q.write(lease,0,{true}) { _,_,_->error("clock") });q.release(lease)
    }
    @Test fun closeRevokesNextWriteWithoutWaitingForAdmittedInflightCall() {
        val q=AacPcmHandoff {1};q.reserve(0,0);q.transfer(0,ByteArray(4))
        val entered=CountDownLatch(1);val leave=CountDownLatch(1);val closed=CountDownLatch(1)
        val failure=java.util.concurrent.atomic.AtomicReference<Throwable>()
        val writer=Thread {
            val lease=q.claim()!!
            try {
                q.write(lease,0,{true}) { _,_,_->entered.countDown();check(leave.await(1,TimeUnit.SECONDS));4 }
                check(closed.await(1,TimeUnit.SECONDS))
                assertNull(q.write(lease,0,{true}) { _,_,_->error("post-close") })
            } catch(e:Throwable) { failure.set(e) }
            finally { q.release(lease) }
        }
        writer.start();assertTrue(entered.await(1,TimeUnit.SECONDS))
        val closer=Thread { q.close();closed.countDown() };closer.start()
        try {assertTrue(closed.await(1,TimeUnit.SECONDS));assertEquals(1,q.occupied())}
        finally {leave.countDown()}
        writer.join(1000);closer.join(1000)
        assertFalse(writer.isAlive);assertFalse(closer.isAlive);assertNull(failure.get());assertEquals(0,q.occupied())
    }
    @Test fun obsoleteClaimCannotAccessReusedSlot() {
        val q=AacPcmHandoff {1};q.reserve(0,0);q.transfer(0,ByteArray(4));val old=q.claim()!!;q.release(old)
        q.reserve(1,0);q.transfer(1,ByteArray(4){9});val next=q.claim()!!
        assertThrows(IllegalStateException::class.java){q.write(old,0,{true}){_,_,_->error("obsolete")}}
        assertThrows(IllegalStateException::class.java){q.release(old)}
        assertEquals(4,q.write(next,0,{true}){b,_,_->assertEquals(9,b[0].toInt());4});q.release(next)
    }
    @Test fun writerLeaseCannotBeUsedByAnotherThread() {
        val q=AacPcmHandoff {1};q.reserve(0,0);q.transfer(0,ByteArray(4));val lease=q.claim()!!
        val failure=java.util.concurrent.atomic.AtomicReference<Throwable>()
        val other=Thread {
            try {
                assertThrows(IllegalStateException::class.java){q.write(lease,0,{true}){_,_,_->error("foreign")}}
                assertThrows(IllegalStateException::class.java){q.release(lease)}
            } catch(e:Throwable){failure.set(e)}
        }
        other.start();other.join(1000);assertFalse(other.isAlive);assertNull(failure.get());q.release(lease)
    }
    @Test fun secondInflightOrForeignLeaseIsRejected() {
        val q=AacPcmHandoff {1};q.reserve(0,0);q.transfer(0,ByteArray(4));val lease=q.claim()!!
        assertThrows(IllegalStateException::class.java){q.claim()}
        assertThrows(IllegalStateException::class.java){AacPcmHandoff {1}.release(lease)}
        q.release(lease);assertThrows(IllegalStateException::class.java){q.release(lease)}
    }
    @Test fun bothResourcesAndReceiverMustAckAndFailureBlocksSuccess() {
        repeat(3) { failed ->
            val ack=AacSplitOwnerAcks();assertFalse(ack.clean())
            repeat(3) { owner -> assertEquals(owner==2,ack.finish(owner,owner!=failed));assertFalse(ack.clean()) }
        }
        val ack=AacSplitOwnerAcks();assertFalse(ack.finish(0,true));assertFalse(ack.finish(1,true));assertFalse(ack.clean())
        assertTrue(ack.finish(2,true));assertTrue(ack.clean())
        assertThrows(IllegalStateException::class.java){ack.finish(2,true)}
    }
    @Test fun launchFailureAccountsForUnstartedOwnersButWaitsForLaunchedFinally() {
        repeat(3) { failAt ->
            val ack=AacSplitOwnerAcks();var cancelled=false;val attempts=ArrayList<Int>()
            assertThrows(IllegalStateException::class.java) {
                ack.launch({ owner -> attempts.add(owner);if(owner==failAt) error("start") },
                    {cancelled=true}, {owner->ack.finish(owner,true)})
            }
            assertTrue(cancelled);assertEquals((0..failAt).toList(),attempts)
            assertEquals(failAt==0,ack.clean())
            for(owner in 0 until failAt) ack.finish(owner,true)
            assertTrue(ack.clean())
        }
    }
}
