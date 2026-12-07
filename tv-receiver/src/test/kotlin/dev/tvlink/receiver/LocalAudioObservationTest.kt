package dev.tvlink.receiver

import dev.tvlink.protocol.AudioPlaybackEpoch
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class LocalAudioObservationTest {
    @Test fun returnedBytesCommittedBeforeRealSleepInterruptAndFinally() {
        val sleeping=CountDownLatch(1);val error=AtomicReference<Throwable?>()
        val epoch=AudioPlaybackEpoch();epoch.transition()
        var offset=0;var finalOffset=-1;var finalEpoch=-1L;var end=0L
        val worker=Thread {
            try {
                localAudioObservation({
                    offset=LocalAudioPolicy.advance(offset,912,1920);epoch.submit(228)
                    assertEquals(912,offset);assertEquals(228L,epoch.epochSubmitted)
                    sleeping.countDown();Thread.sleep(60_000)
                    fail("sleep must be interrupted")
                }, { finalOffset=offset;finalEpoch=epoch.epochSubmitted;end=System.nanoTime() })
            } catch(e: InterruptedException) { } catch(e: Throwable) { error.set(e) }
        }
        worker.start();assertTrue(sleeping.await(1,TimeUnit.SECONDS));worker.interrupt();worker.join(1000)
        assertFalse(worker.isAlive);assertNull(error.get());assertEquals(912,finalOffset);assertEquals(228L,finalEpoch);assertTrue(end>0)
    }
    @Test fun genuineWriteFailurePropagatesAfterFinalize() {
        var finalized=false
        val failure=IllegalArgumentException("invalid returned n")
        try { localAudioObservation({ throw failure }, { finalized=true });fail("failure swallowed") }
        catch(e: IllegalArgumentException) { assertSame(failure,e) }
        assertTrue(finalized)
    }
    @Test fun cutoffWithoutWriteStillFinalizes() {
        var end=0L
        localAudioObservation({ return@localAudioObservation }, { end=System.nanoTime() })
        assertTrue(end>0)
    }
}
