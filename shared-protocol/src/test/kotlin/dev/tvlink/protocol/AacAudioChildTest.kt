package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class AacAudioChildTest {
    private val binding=MediaBinding("A".repeat(32),7,2,MediaBinding.Cause.WRITE)
    private val yes=AacOptIn(true,true,true)
    @Test(timeout=10000) fun `real fresh rebind child proof exchanges config and AU closes with acknowledgement`() {
        val accepted=CompletableFuture<AacAudioChild>()
        val listener=AacAudioChild.listen(binding,yes,{true},{accepted.complete(it)},{accepted.completeExceptionally(it)})
        val offer=AudioOffer.parseRebind(listener.offer.encode(),binding.session,binding.request)
        try {
            listener.start()
            AacAudioChild.connect(offer,InetAddress.getLoopbackAddress(),yes,{true}).use { phone ->
                accepted.get(2,TimeUnit.SECONDS).use { tv ->
                    assertThrows(IllegalStateException::class.java) { phone.send(AacFormat.Au(0,0,10,byteArrayOf(1))) }
                    phone.sendConfig();assertNull(tv.receive())
                    phone.send(AacFormat.Au(0,0,10,byteArrayOf(1,2,3)))
                    val au=tv.receive()!!;assertEquals(0,au.sampleIndex);assertArrayEquals(byteArrayOf(1,2,3),au.payload)
                    assertThrows(IllegalStateException::class.java) { phone.sendConfig() }
                }
            }
        } finally { offer.erase();assertTrue(listener.closeAndAwait()) }
        assertThrows(Exception::class.java) { AacAudioChild.connect(offer,InetAddress.getLoopbackAddress(),yes,{true},200) }
    }
    @Test(timeout=10000) fun `either endpoint optout explicitly declines authenticated child`() {
        for (tvFlags in listOf(yes,yes.copy(explicitAac=false))) {
            val accepted=CompletableFuture<AacAudioChild>();val failed=CompletableFuture<Exception>()
            val listener=AacAudioChild.listen(binding,tvFlags,{true},{accepted.complete(it)},{failed.complete(it)})
            val offer=AudioOffer.parseRebind(listener.offer.encode(),binding.session,7)
            try {
                listener.start()
                val phoneFlags=if(tvFlags.allowed) yes.copy(mediaOn=false) else yes
                assertThrows(Exception::class.java) { AacAudioChild.connect(offer,InetAddress.getLoopbackAddress(),phoneFlags,{true},2000) }
                assertNotNull(failed.get(2,TimeUnit.SECONDS));assertFalse(accepted.isDone)
            } finally { offer.erase();assertTrue(listener.closeAndAwait()) }
        }
    }
    @Test(timeout=10000) fun `AAC hello cannot replace AUDIO BIND or claim listener as video control channel`() {
        val accepted=CompletableFuture<AacAudioChild>()
        val listener=AacAudioChild.listen(binding,yes,{true},{accepted.complete(it)},{accepted.completeExceptionally(it)})
        val secret=listener.offer.secretForConnection()
        try {
            listener.start()
            SecureLink.authenticate(Socket(InetAddress.getLoopbackAddress(),listener.offer.port),secret,true).use { invalid ->
                assertThrows(IllegalStateException::class.java) { invalid.write(SecureLink.Type.AAC_HELLO,7,yes.hello(binding)) }
                invalid.write(SecureLink.Type.VIDEO_BIND,7,listener.offer.binding())
                invalid.diagnosticSocket.soTimeout=2000
                assertThrows(Exception::class.java) { invalid.read() }
            }
            assertFalse(accepted.isDone)
            val offer=AudioOffer.parseRebind(listener.offer.encode(),binding.session,7)
            try {
                AacAudioChild.connect(offer,InetAddress.getLoopbackAddress(),yes,{true}).use { phone ->
                    accepted.get(2,TimeUnit.SECONDS).use { tv -> phone.sendConfig();assertNull(tv.receive()) }
                }
            } finally { offer.erase() }
        } finally { secret.fill(0);assertTrue(listener.closeAndAwait()) }
    }
    @Test(timeout=6000) fun `real ordinary encrypted link rejects AAC sending and injected incoming records`() {
        val server=java.net.ServerSocket(0)
        val client=Socket(InetAddress.getLoopbackAddress(),server.localPort)
        val remote=server.accept();server.close()
        val sendKey=ByteArray(16) { 1 };val receiveKey=ByteArray(16) { 2 }
        try {
            SecureLink.wrapWithKeys(client,sendKey,receiveKey,binding.session).use { control ->
                for(type in listOf(SecureLink.Type.AAC_HELLO,SecureLink.Type.AAC_CONFIG,SecureLink.Type.AAC_AU)) {
                    assertThrows(IllegalStateException::class.java) { control.write(type,7,byteArrayOf(1)) }
                }
                // Raw authenticated record bypasses sender API to exercise receiver enforcement.
                val clear=java.nio.ByteBuffer.allocate(10).put(SecureLink.Type.AAC_CONFIG.ordinal.toByte()).putLong(7).put(1).array()
                val encrypted=RecordCipher(receiveKey).encrypt(clear)
                java.io.DataOutputStream(remote.getOutputStream()).apply { writeInt(encrypted.size);write(encrypted);flush() }
                assertThrows(IllegalStateException::class.java) { control.read() }
            }
        } finally { client.close();remote.close();sendKey.fill(0);receiveKey.fill(0) }
    }
    @Test(timeout=10000) fun `wrong generation hello rejected after fresh original proof`() {
        val accepted=CompletableFuture<AacAudioChild>();val failed=CompletableFuture<Exception>()
        val listener=AacAudioChild.listen(binding,yes,{true},{accepted.complete(it)},{failed.complete(it)})
        val offer=AudioOffer.parseRebind(listener.offer.encode(),binding.session,7)
        try {
            listener.start()
            offer.connect(Socket(),InetAddress.getLoopbackAddress(),2000).use { invalid ->
                invalid.allowAacOnAuthenticatedAudioChild() // Deliberately malformed authenticated child peer.
                invalid.write(SecureLink.Type.AAC_HELLO,7,yes.hello(binding.copy(generation=3)))
                assertEquals(SecureLink.Type.AAC_HELLO,invalid.read().type)
                assertThrows(Exception::class.java) { invalid.read() }
            }
            assertNotNull(failed.get(2,TimeUnit.SECONDS));assertFalse(accepted.isDone)
        } finally { offer.erase();assertTrue(listener.closeAndAwait()) }
    }
}
