package dev.tvlink.receiver

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import kotlin.math.sin

class LocalAudioPolicyTest {
    @Test fun threeSingleFactorVariants() {
        val a=LocalAudioVariant.immediate_play_nonblocking;val b=LocalAudioVariant.first_pcm_play_nonblocking;val c=LocalAudioVariant.first_pcm_play_blocking
        assertTrue(a.immediate);assertFalse(b.immediate);assertEquals(a.blocking,b.blocking)
        assertEquals(b.immediate,c.immediate);assertFalse(b.blocking);assertTrue(c.blocking)
        assertEquals(3,LocalAudioVariant.entries.size)
    }
    @Test fun invalidInputsDoNotClaim() {
        val dir=Files.createTempDirectory("local-audio-test").toFile();val lease=LocalAudioLease()
        try { assertNull(lease.claim(dir,"a".repeat(31),LocalAudioVariant.entries[0].name));assertNull(lease.claim(dir,"a".repeat(32),"A"));assertEquals(0,dir.list()!!.size) }
        finally { dir.deleteRecursively() }
    }
    @Test fun duplicateAndConcurrentRejectedAfterStop() {
        val dir=Files.createTempDirectory("local-audio-test").toFile();val lease=LocalAudioLease();val v=LocalAudioVariant.entries[0].name
        try { assertNotNull(lease.claim(dir,"a".repeat(32),v));assertNull(lease.claim(dir,"b".repeat(32),v));lease.release();assertNull(lease.claim(dir,"a".repeat(32),v));assertNotNull(lease.claim(dir,"b".repeat(32),v)) }
        finally { dir.deleteRecursively() }
    }
    @Test fun partialWritesPreserveOffset() { var n=LocalAudioPolicy.advance(0,400,1920);n=LocalAudioPolicy.advance(n,0,1920);n=LocalAudioPolicy.advance(n,1520,1920);assertEquals(1920,n) }
    @Test(expected=IllegalArgumentException::class) fun negativeWriteRejected() { LocalAudioPolicy.advance(0,-1,1920) }
    @Test(expected=IllegalArgumentException::class) fun overWriteRejected() { LocalAudioPolicy.advance(1900,24,1920) }
    @Test fun scheduleDoesNotCatchUpMissedSlots() { assertEquals(0,LocalAudioPolicy.slot(500_000_000,500_000_000));assertEquals(7,LocalAudioPolicy.slot(500_000_000,579_000_000));assertEquals(30_000_000_000,LocalAudioPolicy.COUNT*LocalAudioPolicy.PERIOD) }
    @Test fun fixtureMatchesSourceFormulaAndStereo() {
        for(index in listOf(0,24,25,99,100,2999)) {
            val pcm=LocalAudioPolicy.fixture(index);assertEquals(1920,pcm.size)
            for(i in 0 until 480) {
                val n=index.toLong()*480+i
                val expected=if(n%48000<12000) (2400*(sin(2*Math.PI*440*n/48000)+sin(2*Math.PI*880*n/48000)+sin(2*Math.PI*1760*n/48000))).toInt().toShort() else 0.toShort()
                val o=i*4;assertEquals(expected,((pcm[o].toInt() and 255) or (pcm[o+1].toInt() shl 8)).toShort());assertEquals(pcm[o],pcm[o+2]);assertEquals(pcm[o+1],pcm[o+3])
            }
        }
    }
}
