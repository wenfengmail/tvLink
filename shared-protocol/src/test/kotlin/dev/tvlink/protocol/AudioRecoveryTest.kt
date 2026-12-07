package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AudioRecoveryTest {
    private val g1=MediaBinding("A".repeat(32),7,1,MediaBinding.Cause.INITIAL)
    private val g2=g1.copy(generation=2,cause=MediaBinding.Cause.WRITE)
    private val g3=g2.copy(generation=3,cause=MediaBinding.Cause.EOF)
    @Test fun freshRequestOnlyAfterMatchingFirstFrameAndInputOnce() {
        val media=MediaRebindState(g1.session,g1.request,false)
        val audio=AudioRecoveryGate()
        assertTrue(audio.request(g1,true,false));assertTrue(audio.offer(g1,true))
        audio.cancel()
        assertTrue(media.adopt(g2,true,true))
        assertFalse(audio.request(g2,true,media.input(g2)))
        assertTrue(media.resourcesReleased(g2,true));assertTrue(media.offered(g2));assertTrue(media.bound(g2));assertTrue(media.ready(g2))
        assertTrue(media.configIdr(2,true));assertFalse(audio.request(g2,true,media.input(g2)))
        assertTrue(media.firstFrame(g2));assertTrue(audio.request(g2,true,media.input(g2)))
        assertFalse(audio.request(g2,true,true));assertTrue(audio.offer(g2,true));assertFalse(audio.offer(g2,true))
    }
    @Test fun cancellationTerminalAndOldCallbacksCannotAdmit() {
        val a=AudioRecoveryGate();assertFalse(a.request(g2,false,true));assertTrue(a.request(g2,true,true))
        assertFalse(a.offer(g1,true));assertFalse(a.offer(g2,false))
        a.cancel();assertFalse(a.offer(g2,true));assertFalse(a.request(g2,true,true))
        assertTrue(a.request(g3,true,true));assertFalse(a.offer(g2,true));assertTrue(a.offer(g3,true));assertFalse(a.owns(g2))
        a.cancel();assertFalse(a.offer(g3,true))
    }
    @Test fun badSessionRequestCauseAndGenerationCannotConsumeOffer() {
        val a=AudioRecoveryGate();a.request(g2,true,true)
        for(t in listOf(g1,g3,g2.copy(session="B".repeat(32)),g2.copy(request=8),g2.copy(cause=MediaBinding.Cause.DECODER)))assertFalse(a.offer(t,true))
        assertTrue(a.offer(g2,true))
    }
    @Test fun strictStatusPreservesG1CompatibilityAndRejectsRelabelledOrMalformedPackets() {
        val legacy="PLAYBACK_HEAD_ADVANCING_UNVERIFIED_AUDIBLE".toByteArray()
        assertArrayEquals(legacy,AudioStatusPacket.encode(g1,String(legacy)))
        assertEquals(String(legacy),AudioStatusPacket.parse(legacy,g1))
        val status=AudioStatusPacket.encode(g2,"FAILED_AUDIO")
        assertEquals("FAILED_AUDIO",AudioStatusPacket.parse(status,g2))
        for(t in listOf(g1,g3,g2.copy(session="B".repeat(32)),g2.copy(request=8),g2.copy(cause=MediaBinding.Cause.EOF)))
            assertThrows(IllegalArgumentException::class.java) { AudioStatusPacket.parse(status,t) }
        for(b in listOf(legacy,byteArrayOf(),status+byteArrayOf(0),status.copyOf(55),g2.withPayload(ByteArray(129){65})))
            assertThrows(IllegalArgumentException::class.java) { AudioStatusPacket.parse(b,g2) }
    }
    @Test fun oldStatusCannotResetNewStickyFailure() {
        val g=AudioStatusGate();assertTrue(g.accept(7,2,"FAILED_AUDIO"))
        assertFalse(g.accept(7,1,"INITIALIZING"));assertFalse(g.accept(7,2,"PLAYBACK_HEAD_ADVANCING_UNVERIFIED_AUDIBLE"))
        assertTrue(g.matches(7,2,"FAILED_AUDIO"));assertFalse(g.accept(6,3,"INITIALIZING"))
        assertTrue(g.accept(7,3,"INITIALIZING"))
    }
    @Test fun oldCleanupCannotClearNewCaptureAndFailureRetainsSlotAcrossTargets() {
        val slot=AudioCaptureOwnership<Any,Any>();val owner=Any();val old=Any();val fresh=Any()
        val a=slot.reserve(owner,old) { Any() }
        assertNull(slot.owned(owner,fresh));assertFalse(slot.released(a,false))
        assertThrows(IllegalStateException::class.java) { slot.reserve(Any(),fresh) { Any() } }
        assertTrue(slot.released(a,true));val b=slot.reserve(owner,fresh) { Any() }
        assertNull(slot.owned(owner,old));assertFalse(slot.released(a,true));assertSame(b,slot.owned(owner,fresh))
    }
    @Test(timeout=3000) fun unjoinedWorkerCannotPermitNewCapture() {
        val exit=CountDownLatch(1);val started=CountDownLatch(1)
        val old=Thread { started.countDown();exit.await() }.apply { start() }
        try { assertTrue(started.await(1,TimeUnit.SECONDS));assertFalse(MediaThreadHandoff.stopped(old,10,10)) }
        finally { exit.countDown() }
        assertTrue(MediaThreadHandoff.stopped(old,1000,1000))
    }
    @Test fun udpRemainsGenerationOneOnlyAndAudioFailureDoesNotEndVideo() {
        assertFalse(UdpAudioTransport.enabled(true,true,true,2));assertTrue(UdpAudioTransport.enabled(true,true,true,1))
        val video=MediaRebindState(g1.session,7,false);video.configIdr(1,true);video.firstFrame(g1)
        val audio=AudioStatusGate();audio.accept(7,1,"FAILED_AUDIO")
        assertTrue(video.input(g1))
    }
    @Test(timeout=10000) fun realFreshG2ProofBindRejectsUnrelatedAuthWrongBindThenDeliversG2Pcm() {
        val admitted=CompletableFuture<SecureLink>()
        AudioListener(g2.session,7,{true},{admitted.complete(it)},{admitted.completeExceptionally(it)},2,g2.cause).use { l ->
            val offer=AudioOffer.parseRebind(l.offer.encode(),g2.session,7)
            assertEquals(g2,offer.mediaBinding)
            assertThrows(IllegalArgumentException::class.java) { AudioOffer.parseRebind(offer.encode(),g2.session,8) }
            val originalSecret=offer.secretForConnection();l.start()
            val unrelated=Socket(InetAddress.getLoopbackAddress(),offer.port)
            assertThrows(Exception::class.java) { SecureLink.authenticate(unrelated,SecureLink.newCode(),true) };unrelated.close()
            val bad=Socket(InetAddress.getLoopbackAddress(),offer.port)
            SecureLink.authenticate(bad,originalSecret,true).use { p ->
                p.write(SecureLink.Type.AUDIO_BIND,7,g2.copy(cause=MediaBinding.Cause.EOF).encode());bad.soTimeout=2000
                assertThrows(Exception::class.java) { p.read() }
            }
            assertFalse(admitted.isDone)
            offer.connect(Socket(),InetAddress.getLoopbackAddress(),5000).use { phone ->
                admitted.get(2,TimeUnit.SECONDS).use { tv ->
                    phone.write(SecureLink.Type.AUDIO_PCM,7,AudioPcm.encode(2,0,1,ByteArray(AudioPcm.FRAME_BYTES){12}))
                    val packet=tv.read();assertEquals(7L,packet.request);assertEquals(2L,AudioPcm.parse(packet.bytes,2).generation)
                    assertThrows(IllegalArgumentException::class.java) { AudioPcm.parse(packet.bytes,1) }
                }
            }
            val next=AudioOffer.create(g3.session,7,offer.port,3,g3.cause)
            assertFalse(originalSecret.contentEquals(next.secretForConnection()));next.erase();offer.erase();originalSecret.fill(0)
        }
    }
}
