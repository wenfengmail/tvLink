package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class UdpAudioTransportTest {
    private val session = "0123456789ABCDEF0123456789ABCDEF"
    private fun binding(request: Long = 7) = UdpAudioTransport.binding(session, request, 1)
    private fun links(action: (SecureLink, SecureLink) -> Unit) {
        val executor = Executors.newSingleThreadExecutor()
        val code = SecureLink.newCode()
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val future = executor.submit<SecureLink> { SecureLink.authenticate(server.accept(), code, false) }
            try {
                SecureLink.authenticate(Socket(InetAddress.getLoopbackAddress(), server.localPort), code, true).use { phone ->
                    future.get(3, TimeUnit.SECONDS).use { tv -> action(phone, tv) }
                }
            } finally { executor.shutdownNow();code.fill(0) }
        }
    }
    @Test fun bothOptinsAndCurrentParentGenerationAreRequired() {
        for(a in listOf(false,true)) for(b in listOf(false,true)) for(c in listOf(false,true)) {
            assertEquals(a && b && c, UdpAudioTransport.enabled(a,b,c,1))
            assertFalse(UdpAudioTransport.enabled(a,b,c,2))
        }
    }
    @Test(timeout=8000) fun authenticatedEndpointNegotiationTwoFragmentsAndImmediateClose() = links { phone, tv ->
        val executor = Executors.newSingleThreadExecutor()
        UdpAudioTransport(binding()) { true }.use { sender ->
            UdpAudioTransport(binding()) { true }.use { receiver ->
                try {
                    val ready = executor.submit { receiver.tv(tv) }
                    sender.phone(phone);ready.get(3,TimeUnit.SECONDS)
                    val pcm = ByteArray(1920) { (it % 251).toByte() }
                    sender.send(0,123456789,pcm)
                    assertNull(receiver.receive())
                    val chunk = receiver.receive()!!
                    assertArrayEquals(pcm,chunk.pcm);assertEquals(123456789L,chunk.sourceNs)
                    assertEquals(0L,chunk.sequence);assertEquals(1L,chunk.generation)
                    assertEquals(2L,sender.packets);assertEquals(2L,receiver.packets)
                    assertThrows(IllegalStateException::class.java) { sender.phone(phone) }
                    val idle = executor.submit { while(true) receiver.receive() }
                    receiver.close()
                    assertThrows(java.util.concurrent.ExecutionException::class.java) { idle.get(1,TimeUnit.SECONDS) }
                    sender.close()
                    assertThrows(IllegalStateException::class.java) { sender.send(1,1,pcm) }
                } finally { executor.shutdownNow() }
            }
        }
    }
    @Test(timeout=8000) fun realWorkerDropReorderMalformedAndIdleExpiryMatrix() = links { phone,tv ->
        val executor=Executors.newSingleThreadExecutor()
        UdpAudioTransport(binding()) { true }.use { sender ->
            UdpAudioTransport(binding()) { true }.use { receiver ->
                try {
                    val ready=executor.submit { receiver.tv(tv) };sender.phone(phone);ready.get(3,TimeUnit.SECONDS)
                    val socketField=UdpAudioTransport::class.java.getDeclaredField("socket").apply { isAccessible=true }
                    val codecField=UdpAudioTransport::class.java.getDeclaredField("codec").apply { isAccessible=true }
                    val socket=socketField.get(sender) as java.net.DatagramSocket
                    val codec=codecField.get(sender) as UdpAudioCodec
                    val pcm=ByteArray(1920) { (it % 239).toByte() }
                    fun deliver(packet: ByteArray): AudioPcm.Chunk? {
                        socket.send(java.net.DatagramPacket(packet,packet.size));return receiver.receive()
                    }
                    val missing=codec.packetize(0,11,pcm)
                    assertNull(deliver(missing[0]))
                    val deadline=System.nanoTime()+150_000_000
                    while(receiver.droppedChunks==0L && System.nanoTime()<deadline) assertNull(receiver.receive())
                    assertEquals(1L,receiver.droppedChunks)
                    assertNull(deliver(missing[1]))
                    val next=codec.packetize(1,12,pcm)
                    val bad=next[0].copyOf().also { it[it.lastIndex]=(it.last().toInt() xor 1).toByte() }
                    assertNull(deliver(bad));assertTrue(receiver.rejectedPackets>=2)
                    assertNull(deliver(next[1]))
                    val complete=deliver(next[0])!!
                    assertEquals(1L,complete.sequence);assertEquals(12L,complete.sourceNs);assertArrayEquals(pcm,complete.pcm)
                    assertNull(deliver(next[0]))
                    sender.send(2,13,pcm);assertNull(receiver.receive());assertEquals(2L,receiver.receive()!!.sequence)
                } finally { executor.shutdownNow() }
            }
        }
    }
    @Test(timeout=10000) fun wrongParentOldRequestAndGenerationFailNegotiation() {
        for(field in 0..3) links { phone,tv ->
            UdpAudioTransport(binding()) { true }.use { receiver ->
                val parent=if(field==1) ByteArray(16) else binding().parent
                val payload=java.nio.ByteBuffer.allocate(36).put(parent).putLong(if(field==2) 8 else 7)
                    .putLong(if(field==3) 2 else 1).putInt(12345).array()
                phone.write(SecureLink.Type.AUDIO_UDP_REQUEST,if(field==0) 8 else 7,payload)
                assertThrows(IllegalArgumentException::class.java) { receiver.tv(tv) }
            }
        }
    }
    @Test(timeout=6000) fun closeInterruptsPendingAuthenticatedNegotiation() = links { phone,tv ->
        val executor=Executors.newSingleThreadExecutor()
        UdpAudioTransport(binding()) { true }.use { sender ->
            try {
                val pending=executor.submit { sender.phone(phone) }
                assertEquals(SecureLink.Type.AUDIO_UDP_REQUEST,tv.read().type)
                sender.close()
                assertThrows(java.util.concurrent.ExecutionException::class.java) { pending.get(1,TimeUnit.SECONDS) }
            } finally { executor.shutdownNow() }
        }
    }
    @Test(timeout=6000) fun cancelBeforeSetupAndSocketExceptionCannotReady() = links { phone,tv ->
        val current = AtomicBoolean(false)
        UdpAudioTransport(binding()) { current.get() }.use { sender ->
            assertThrows(IllegalStateException::class.java) { sender.phone(phone) }
            sender.close();current.set(true)
            assertThrows(IllegalStateException::class.java) { sender.phone(phone) }
        }
        UdpAudioTransport(binding()) { true }.use { receiver ->
            phone.close()
            assertThrows(java.io.EOFException::class.java) { receiver.tv(tv) }
        }
    }
    @Test fun importedSecretIsErasedAndCannotExportAfterClose() {
        val bytes = ByteArray(64) { 9 }
        val material = UdpAudioKeyMaterial.importAuthenticated(bytes)
        assertTrue(bytes.all { it == 0.toByte() })
        val exported = material.exportAuthenticated();assertTrue(exported.all { it == 9.toByte() });exported.fill(0)
        material.close()
        assertThrows(IllegalStateException::class.java) { material.exportAuthenticated() }
    }
    @Test fun invalidSessionCannotCreateBinding() {
        assertThrows(IllegalArgumentException::class.java) { UdpAudioTransport.binding("localhost",7,1) }
    }
}
