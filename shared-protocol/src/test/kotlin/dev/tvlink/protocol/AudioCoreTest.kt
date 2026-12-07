package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class AudioCoreTest {
    private val session="A".repeat(32)
    @Test fun `target UID and media game unknown eligibility excludes other UID and forbidden capture`() {
        for(usage in listOf(0,1,14))assertTrue(AudioPcm.eligible(10123,10123,usage,true))
        assertFalse(AudioPcm.eligible(10123,10124,1,true))
        assertFalse(AudioPcm.eligible(10123,10123,1,false))
        assertFalse(AudioPcm.eligible(2000,2000,1,true))
        for(usage in listOf(2,3,4,5,6,7,8,11,12,13,16))assertFalse(AudioPcm.eligible(10123,10123,usage,true))
    }
    @Test fun `PCM roundtrip fixes explicit format and bandwidth`() {
        val bytes=ByteArray(AudioPcm.FRAME_BYTES) { (it%127).toByte() }
        val c=AudioPcm.parse(AudioPcm.encode(2,10,1234,bytes),2)
        assertEquals(2,c.generation);assertEquals(10,c.sequence);assertEquals(1234,c.sourceNs)
        assertArrayEquals(bytes,c.pcm)
        assertEquals(1536000,AudioPcm.RATE*AudioPcm.CHANNELS*16)
    }
    @Test fun `PCM RMS distinguishes silent samples and signed sixteen bit energy`() {
        assertEquals(0.0,AudioPcm.rms(ByteArray(AudioPcm.FRAME_BYTES)),0.0)
        val b=ByteArray(AudioPcm.FRAME_BYTES)
        for(i in b.indices step 2) { b[i]=0x18;b[i+1]=0xfc.toByte() }
        assertEquals(1000.0,AudioPcm.rms(b),0.001)
    }
    @Test fun `old generation or malformed PCM is rejected`() {
        val bytes=AudioPcm.encode(1,0,0,ByteArray(AudioPcm.FRAME_BYTES))
        assertThrows(IllegalArgumentException::class.java) { AudioPcm.parse(bytes,2) }
        assertThrows(IllegalArgumentException::class.java) { AudioPcm.parse(bytes.copyOf(bytes.size-1),1) }
        assertThrows(IllegalArgumentException::class.java) { AudioPcm.encode(0,0,0,ByteArray(AudioPcm.FRAME_BYTES)) }
        assertThrows(IllegalArgumentException::class.java) { AudioPcm.encode(1,-1,0,ByteArray(AudioPcm.FRAME_BYTES)) }
    }
    @Test fun `owner revocation old callback duplicate and request mismatch cannot revive audio`() {
        val run=AudioLifetime(5,2)
        assertFalse(run.accept(5,2,0,false));assertFalse(run.accept(6,2,0,true))
        assertFalse(run.accept(5,1,0,true));assertTrue(run.accept(5,2,0,true))
        assertFalse(run.accept(5,2,0,true));assertTrue(run.accept(5,2,1,true))
        run.close();assertFalse(run.accept(5,2,2,true))
    }
    @Test fun `clock anchors tolerate arbitrary independent clock origins without absolute subtraction`() {
        assertEquals(0L,AudioPcm.relativeError(900000010,900000000,1000010,1000000))
        assertEquals(5L,AudioPcm.relativeError(900000020,900000000,1000025,1000000))
    }
    @Test fun `audio offer wrong session request and video channel are rejected`() {
        val a=AudioOffer.create(session,3,32100)
        val encoded=a.encode()
        assertThrows(IllegalArgumentException::class.java) { AudioOffer.parse(encoded,"B".repeat(32),3) }
        assertThrows(IllegalArgumentException::class.java) { AudioOffer.parse(encoded,session,4) }
        assertThrows(IllegalArgumentException::class.java) { VideoOffer.parse(encoded,session,3) }
        val v=VideoOffer.create(session,3,32100)
        assertThrows(IllegalArgumentException::class.java) { AudioOffer.parse(v.encode(),session,3) }
        assertFalse(a.binding().contentEquals(v.binding()))
        a.erase();v.erase()
    }
    @Test fun `new audio offers have independent secrets`() {
        val a=AudioOffer.create(session,3,32100);val b=AudioOffer.create(session,3,32100)
        assertFalse(a.secretForConnection().contentEquals(b.secretForConnection()))
        a.erase();b.erase()
    }
    @Test(timeout=10000) fun `real authenticated audio socket delivers PCM and rejects offer replay after admission`() {
        val accepted=CompletableFuture<SecureLink>()
        AudioListener(session,7,{true},{accepted.complete(it)},{accepted.completeExceptionally(it)}).use { listener ->
            val offer=AudioOffer.parse(listener.offer.encode(),session,7)
            listener.start()
            offer.connect(Socket(),InetAddress.getLoopbackAddress(),5000).use { phone ->
                accepted.get(2,TimeUnit.SECONDS).use { tv ->
                    val bytes=ByteArray(AudioPcm.FRAME_BYTES) { 12 }
                    phone.write(SecureLink.Type.AUDIO_PCM,7,AudioPcm.encode(1,0,10,bytes))
                    val record=tv.read()
                    assertEquals(SecureLink.Type.AUDIO_PCM,record.type);assertEquals(7,record.request)
                    assertArrayEquals(bytes,AudioPcm.parse(record.bytes,1).pcm)
                    assertNotEquals(session,phone.sessionId)
                    assertEquals(phone.sessionId,tv.sessionId)
                }
            }
            listener.close()
            assertThrows(Exception::class.java) { offer.connect(Socket(),InetAddress.getLoopbackAddress(),500) }
            offer.erase()
        }
    }
    @Test(timeout=10000) fun `wrong bind type cannot claim valid audio listener`() {
        val accepted=CompletableFuture<SecureLink>()
        AudioListener(session,9,{true},{accepted.complete(it)},{accepted.completeExceptionally(it)}).use { listener ->
            val code=listener.offer.secretForConnection();listener.start()
            val socket=Socket(InetAddress.getLoopbackAddress(),listener.offer.port)
            SecureLink.authenticate(socket,code,true).use { invalid ->
                invalid.write(SecureLink.Type.VIDEO_BIND,9,listener.offer.binding())
                socket.soTimeout=2000
                assertThrows(Exception::class.java) { invalid.read() }
            }
            assertFalse(accepted.isDone)
            val valid=AudioOffer.parse(listener.offer.encode(),session,9)
            valid.connect(Socket(),InetAddress.getLoopbackAddress(),5000).use { phone ->
                accepted.get(2,TimeUnit.SECONDS).use { tv ->
                    phone.write(SecureLink.Type.AUDIO_PCM,9,AudioPcm.encode(1,0,0,ByteArray(AudioPcm.FRAME_BYTES)))
                    assertEquals(SecureLink.Type.AUDIO_PCM,tv.read().type)
                }
            }
            valid.erase();code.fill(0)
        }
    }
    @Test(timeout=6000) fun `cancelled audio offer cannot accept a late authenticated callback`() {
        val current=java.util.concurrent.atomic.AtomicBoolean(true)
        val accepted=CompletableFuture<SecureLink>()
        AudioListener(session,2,{current.get()},{accepted.complete(it)},{ }).use { listener ->
            val offer=AudioOffer.parse(listener.offer.encode(),session,2)
            current.set(false);listener.start();listener.close()
            assertThrows(Exception::class.java) { offer.connect(Socket(),InetAddress.getLoopbackAddress(),500) }
            assertFalse(accepted.isDone);offer.erase()
        }
    }
}
