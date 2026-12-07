package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.AEADBadTagException

class ProbeProtocolTest {
    @Test fun `pairing authenticates both directions and transfers records BitsUT`() {
        ServerSocket(0).use { listener ->
            val worker = Executors.newSingleThreadExecutor()
            val code = SecureLink.newCode()
            try {
                val reply = worker.submit<String> {
                    SecureLink.authenticate(listener.accept(), code, phone = false).use { tv ->
                        val request = tv.read()
                        assertEquals(SecureLink.Type.FRAME, request.type)
                        assertEquals(4L, request.request)
                        assertArrayEquals(byteArrayOf(6, 8), request.bytes)
                        tv.write(SecureLink.Type.RETURN, request.request)
                        tv.sessionId
                    }
                }
                SecureLink.authenticate(Socket("127.0.0.1", listener.localPort), code, phone = true).use { phone ->
                    phone.write(SecureLink.Type.FRAME, 4, byteArrayOf(6, 8))
                    assertEquals(SecureLink.Type.RETURN, phone.read().type)
                    assertEquals(reply.get(3, TimeUnit.SECONDS), phone.sessionId)
                    assertTrue(phone.sessionId.matches(Regex("[0-9A-F]{32}")))
                    assertEquals(phone.sessionId.take(16), phone.sessionTag)
                }
            } finally { worker.shutdownNow() }
        }
    }

    @Test fun `wrong pairing code is rejected on both sides BitsUT`() {
        ServerSocket(0).use { listener ->
            val worker = Executors.newSingleThreadExecutor()
            try {
                val tv = worker.submit<Boolean> {
                    runCatching { SecureLink.authenticate(listener.accept(), ByteArray(16), phone = false).close() }.isFailure
                }
                assertTrue(runCatching {
                    SecureLink.authenticate(Socket("127.0.0.1", listener.localPort), ByteArray(16) { 1 }, phone = true).close()
                }.isFailure)
                assertTrue(tv.get(3, TimeUnit.SECONDS))
            } finally { worker.shutdownNow() }
        }
    }

    @Test fun `records reject replay tampering and a different session key BitsUT`() {
        val key = ByteArray(16) { 42 }
        val tx = RecordCipher(key)
        val rx = RecordCipher(key)
        val record = tx.encrypt(byteArrayOf(7))
        assertArrayEquals(byteArrayOf(7), rx.decrypt(record))
        assertThrows(AEADBadTagException::class.java) { rx.decrypt(record) }
        val second = tx.encrypt(byteArrayOf(8))
        val modified = second.clone().apply { this[0] = (this[0].toInt() xor 1).toByte() }
        assertThrows(AEADBadTagException::class.java) { rx.decrypt(modified) }
        assertArrayEquals(byteArrayOf(8), rx.decrypt(second))
        assertThrows(AEADBadTagException::class.java) { RecordCipher(ByteArray(16)).decrypt(record) }
    }

    @Test fun `a stale request cannot activate or control a new target BitsUT`() {
        val scope = RequestScope()
        assertFalse(scope.accepts(0))
        assertTrue(scope.begin(3))
        assertFalse(scope.begin(4))
        scope.clear()
        assertFalse(scope.begin(3))
        assertTrue(scope.begin(4))
        assertFalse(scope.accepts(3))
        assertTrue(scope.accepts(4))
    }

    @Test fun `gesture cancel rejects residual MOVE and primary display never accepts input BitsUT`() {
        val gesture = TargetGesture()
        assertFalse(gesture.accept(0, Control.DOWN))
        assertFalse(gesture.accept(-1, Control.BACK))
        assertTrue(gesture.accept(2, Control.DOWN))
        assertFalse(gesture.accept(2, Control.BACK))
        assertTrue(gesture.accept(2, Control.CANCEL))
        assertFalse(gesture.accept(2, Control.MOVE))
        assertTrue(gesture.accept(2, Control.BACK))
    }

    @Test fun `malformed coordinates and codec headers fail validation BitsUT`() {
        val invalid = TargetInput(Control.DOWN, Float.NaN, 0f).encode()
        assertThrows(IllegalArgumentException::class.java) { TargetInput.decode(invalid) }
        assertThrows(IllegalArgumentException::class.java) { ProbeMedia.parseConfig(ByteBuffer.allocate(9).putInt(99).array()) }
        val frame = ProbeMedia.parseFrame(ProbeMedia.frame(27, 9000, ByteBuffer.wrap(byteArrayOf(5))))
        assertEquals(27L, frame.id)
        assertEquals(9000L, frame.ptsUs)
        val target = ByteBuffer.allocate(1)
        frame.copyTo(target)
        assertArrayEquals(byteArrayOf(5), target.array())
    }

    @Test fun `parsed AVC copies only the payload to a direct buffer BitsUT`() {
        val payload = ByteArray(SecureLink.MAX_PAYLOAD - 16) { (it * 31).toByte() }
        val frame = ProbeMedia.parseFrame(ProbeMedia.frame(Long.MAX_VALUE, 0, ByteBuffer.wrap(payload)))
        val target = ByteBuffer.allocateDirect(payload.size + 2)
        target.put(0, 23).put(payload.size + 1, 42).position(1)
        target.limit(payload.size + 1)
        assertEquals(Long.MAX_VALUE, frame.id)
        assertEquals(0L, frame.ptsUs)
        assertEquals(payload.size, frame.size)
        frame.copyTo(target)
        assertEquals(payload.size + 1, target.position())
        target.flip()
        assertEquals(23.toByte(), target.get())
        assertArrayEquals(payload, ByteArray(payload.size).also { target.get(it) })
        target.limit(target.capacity())
        assertEquals(42.toByte(), target.get())
    }

    @Test fun `frame parser rejects missing or oversized body and invalid metadata BitsUT`() {
        for (raw in listOf(ByteArray(15), ByteBuffer.allocate(16).putLong(1L).array(),
            ByteBuffer.allocate(SecureLink.MAX_PAYLOAD + 1).putLong(1L).array(),
            ByteBuffer.allocate(17).putLong(0L).putLong(1L).array(),
            ByteBuffer.allocate(17).putLong(1L).putLong(-1L).array(),
        )) {
            assertThrows(IllegalArgumentException::class.java) { ProbeMedia.parseFrame(raw) }
        }
    }
}
