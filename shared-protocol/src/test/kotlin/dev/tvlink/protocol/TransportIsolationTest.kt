package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class TransportIsolationTest {
    @Test fun `stopped producer avoids copy and releases queued bytes before writer completes BitsUT`() {
        val queue = BoundedVideoQueue()
        queue.offer(SecureLink.Type.FRAME, ByteArray(100), 1)
        queue.offer(SecureLink.Type.FRAME, ByteArray(200), 2)
        val writing = checkNotNull(queue.poll())
        assertEquals(300, queue.retainedBytes)
        queue.close()
        assertEquals(100, queue.retainedBytes)
        assertNull(queue.copyIfOpen { fail("stopped producer copied a frame"); byteArrayOf(1) })
        assertNull(queue.poll())
        queue.complete(writing)
        assertEquals(0, queue.retainedBytes)
        queue.complete(writing); queue.close()
        assertEquals(0, queue.retainedBytes)
    }

    @Test fun `active producer copies once and exact age failure keeps packet owned until close BitsUT`() {
        var now = 0L
        val queue = BoundedVideoQueue { now }
        var copies = 0
        val copied = checkNotNull(queue.copyIfOpen { copies++; ByteArray(10) })
        queue.offer(SecureLink.Type.FRAME, copied, 1)
        now = 200_000_000L
        assertThrows(IllegalStateException::class.java) { queue.poll() }
        assertEquals(1, copies)
        assertEquals(10, queue.retainedBytes)
        queue.close()
        assertEquals(0, queue.retainedBytes)
    }

    private fun assertRemoteClosed(socket: Socket) {
        socket.soTimeout = 1000
        try { assertEquals(-1, socket.getInputStream().read()) }
        catch (_: java.net.SocketException) { /* EOF and TCP reset both prove the pending wire ended. */ }
    }
    private class ControlPair : AutoCloseable {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val executor = Executors.newCachedThreadPool()
        val phone: SecureLink
        val tv: SecureLink
        init {
            val code = SecureLink.newCode()
            val pending = executor.submit<SecureLink> { SecureLink.authenticate(server.accept(), code, false) }
            phone = SecureLink.authenticate(Socket(server.inetAddress, server.localPort), code, true)
            tv = pending.get(2, TimeUnit.SECONDS)
            code.fill(0)
        }
        override fun close() { phone.close(); tv.close(); server.close(); executor.shutdownNow() }
    }

    @Test(timeout = 10000) fun `paircode control carries capability and survives real video write deadline`() {
        ControlPair().use { control ->
            val admitted = CompletableFuture<SecureLink>()
            val active = AtomicBoolean(true)
            VideoListener(control.tv.sessionId, 11, { active.get() }, { admitted.complete(it) }, { admitted.completeExceptionally(it) }).use { listener ->
                listener.start()
                control.tv.write(SecureLink.Type.VIDEO_OFFER, 11, listener.offer.encode())
                val record = control.phone.read()
                assertEquals(SecureLink.Type.VIDEO_OFFER, record.type)
                val offer = VideoOffer.parse(record.bytes, control.phone.sessionId, record.request)
                val socket = Socket().apply { sendBufferSize = 1024 }
                offer.connect(socket, InetAddress.getLoopbackAddress(), 5000).use { video ->
                    admitted.get(2, TimeUnit.SECONDS).use { unreadVideo ->
                        val writing = CountDownLatch(1)
                        val blocked = control.executor.submit<SecureLink.WriteMetric> {
                            writing.countDown()
                            var failed: SecureLink.WriteMetric? = null
                            try {
                                val payload = ByteArray(SecureLink.MAX_PAYLOAD)
                                repeat(32) { video.write(SecureLink.Type.FRAME, 11, payload, it + 1L) { failed = it } }
                                error("Unread video unexpectedly accepted all bounded writes")
                            } catch (e: SocketTimeoutException) {
                                checkNotNull(failed).also { assertEquals("deadline", it.outcome) }
                            }
                        }
                        assertTrue(writing.await(1, TimeUnit.SECONDS))
                        val controlRoundTrip = control.executor.submit {
                            val input = control.tv.read()
                            assertEquals(SecureLink.Type.INPUT, input.type)
                            assertEquals(Control.BACK, TargetInput.decode(input.bytes).kind)
                            control.tv.write(SecureLink.Type.PING)
                        }
                        control.phone.write(SecureLink.Type.INPUT, 11, TargetInput(Control.BACK).encode())
                        assertEquals(SecureLink.Type.PING, control.phone.read().type)
                        controlRoundTrip.get(1, TimeUnit.SECONDS)
                        val deadline = blocked.get(5, TimeUnit.SECONDS)
                        assertTrue(deadline.elapsedNs >= 750_000_000L)
                        assertTrue(deadline.elapsedNs < 2_000_000_000L)
                        println("loopback videoDeadlineNs=${deadline.elapsedNs} writerOutcome=${deadline.outcome} budgetMs=750")
                        assertTrue(socket.isClosed)
                        // Control is independently usable AFTER the actual 750 ms media abort.
                        control.phone.write(SecureLink.Type.RETURN, 11)
                        assertEquals(SecureLink.Type.RETURN, control.tv.read().type)
                        control.tv.write(SecureLink.Type.PING)
                        assertEquals(SecureLink.Type.PING, control.phone.read().type)
                        println("loopback authenticatedControlAfterVideoDeadline=success liveDevices=0")
                        assertNotNull(unreadVideo)
                    }
                }
                offer.erase(); active.set(false)
            }
        }
    }

    @Test(timeout = 10000) fun `wrong capability from same IP and stalled first arrival do not consume legitimate chance`() {
        ControlPair().use { control ->
            val admitted = CompletableFuture<SecureLink>()
            VideoListener(control.tv.sessionId, 12, { true }, { admitted.complete(it) }, { admitted.completeExceptionally(it) }).use { listener ->
                listener.start()
                Socket(InetAddress.getLoopbackAddress(), listener.offer.port).use { stalled ->
                    val attacker = Socket(InetAddress.getLoopbackAddress(), listener.offer.port)
                    assertThrows(java.io.IOException::class.java) { SecureLink.authenticate(attacker, SecureLink.newCode(), true) }
                    assertFalse(admitted.isDone)
                    val legitimate = listener.offer.connect(Socket(), InetAddress.getLoopbackAddress(), 5000)
                    legitimate.use { phone ->
                        admitted.get(2, TimeUnit.SECONDS).use { tv ->
                            phone.write(SecureLink.Type.START, 12, ProbeMedia.Size(1920, 1080).encode())
                            assertEquals(SecureLink.Type.START, tv.read().type)
                            assertRemoteClosed(stalled)
                        }
                    }
                }
            }
        }
    }

    @Test(timeout = 10000) fun `proof with stale request binding is rejected without consuming capability`() {
        ControlPair().use { control ->
            val admitted = CompletableFuture<SecureLink>()
            VideoListener(control.tv.sessionId, 13, { true }, { admitted.complete(it) }, { admitted.completeExceptionally(it) }).use { listener ->
                listener.start()
                val code = listener.offer.secretForConnection()
                SecureLink.authenticate(Socket(InetAddress.getLoopbackAddress(), listener.offer.port), code, true).use { stale ->
                    val wrong = listener.offer.binding().copyOf().also { it[it.lastIndex] = 99 }
                    stale.write(SecureLink.Type.VIDEO_BIND, 99, wrong)
                    assertThrows(java.io.IOException::class.java) { stale.read() }
                }
                code.fill(0)
                listener.offer.connect(Socket(), InetAddress.getLoopbackAddress(), 5000).use {
                    admitted.get(2, TimeUnit.SECONDS).close()
                }
            }
        }
    }

    @Test fun `encrypted offer version session and request must exactly match`() {
        VideoOffer.create("A".repeat(32), 14, 1234).let { offer ->
            val bytes = offer.encode()
            assertThrows(IllegalArgumentException::class.java) { VideoOffer.parse(bytes, "B".repeat(32), 14) }
            assertThrows(IllegalArgumentException::class.java) { VideoOffer.parse(bytes, "A".repeat(32), 15) }
            bytes[3] = 0
            assertThrows(IllegalArgumentException::class.java) { VideoOffer.parse(bytes, "A".repeat(32), 14) }
            offer.erase()
        }
    }

    @Test(timeout = 10000) fun `cancel invalidates listener and accepted callback cannot revive old request`() {
        ControlPair().use { control ->
            val current = AtomicBoolean(true)
            val accepted = AtomicBoolean()
            val listener = VideoListener(control.tv.sessionId, 15, { current.get() }, { accepted.set(true); it.close() }, {})
            listener.start()
            Socket(InetAddress.getLoopbackAddress(), listener.offer.port).use { pending ->
                current.set(false); listener.close()
                assertRemoteClosed(pending)
                assertFalse(accepted.get())
                assertThrows(java.io.IOException::class.java) { Socket(InetAddress.getLoopbackAddress(), listener.offer.port) }
            }
        }
    }

    @Test(timeout = 10000) fun `accepted capability is one shot and idle video does not time out control`() {
        ControlPair().use { control ->
            val admitted = CompletableFuture<SecureLink>()
            VideoListener(control.tv.sessionId, 16, { true }, { admitted.complete(it) }, { admitted.completeExceptionally(it) }).use { listener ->
                listener.start()
                listener.offer.connect(Socket(), InetAddress.getLoopbackAddress(), 5000).use {
                    admitted.get(2, TimeUnit.SECONDS).use { video ->
                        listener.close()
                        assertThrows(java.io.IOException::class.java) { Socket(InetAddress.getLoopbackAddress(), listener.offer.port) }
                        control.phone.write(SecureLink.Type.PING)
                        assertEquals(SecureLink.Type.PING, control.tv.read().type)
                        assertNotNull(video)
                    }
                }
            }
        }
    }

    @Test(timeout = 10000) fun `new handshake has distinct directional keys even with same authentication secret`() {
        val code = SecureLink.newCode()
        val keys = mutableListOf<ByteArray>()
        val sessions = mutableListOf<String>()
        repeat(2) {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                val executor = Executors.newSingleThreadExecutor()
                try {
                    val pending = executor.submit<SecureLink> { SecureLink.authenticate(server.accept(), code, false) }
                    SecureLink.authenticate(Socket(server.inetAddress, server.localPort), code, true).use { phone ->
                        pending.get(2, TimeUnit.SECONDS).use { tv ->
                            fun key(peer: SecureLink, name: String): ByteArray {
                                val cipher = SecureLink::class.java.getDeclaredField(name).apply { isAccessible = true }.get(peer)
                                return (cipher.javaClass.getDeclaredField("secret").apply { isAccessible = true }.get(cipher) as javax.crypto.spec.SecretKeySpec).encoded
                            }
                            val send = key(phone, "send"); val receive = key(phone, "receive")
                            assertFalse(send.contentEquals(receive))
                            assertArrayEquals(send, key(tv, "receive"))
                            assertArrayEquals(receive, key(tv, "send"))
                            keys += send; keys += receive; sessions += phone.sessionId
                            phone.write(SecureLink.Type.PING)
                            assertEquals(SecureLink.Type.PING, tv.read().type)
                        }
                    }
                } finally { executor.shutdownNow() }
            }
        }
        assertNotEquals(sessions[0], sessions[1])
        for (i in keys.indices) for (j in 0 until i) assertFalse(keys[i].contentEquals(keys[j]))
        keys.forEach { it.fill(0) }; code.fill(0)
    }

    @Test fun `queue capacity includes outstanding writer and never evicts reference frames`() {
        val queue = BoundedVideoQueue()
        repeat(4) { queue.offer(SecureLink.Type.FRAME, byteArrayOf(it.toByte()), it + 1L) }
        val first = checkNotNull(queue.poll())
        assertThrows(IllegalStateException::class.java) { queue.offer(SecureLink.Type.FRAME, byteArrayOf(5), 5) }
        queue.complete(first)
        queue.offer(SecureLink.Type.FRAME, byteArrayOf(5), 5)
        for (id in 2L..5L) { val packet = checkNotNull(queue.poll()); assertEquals(id, packet.frame); queue.complete(packet) }
        assertNull(queue.poll())
        queue.close()
        assertThrows(IllegalStateException::class.java) { queue.offer(SecureLink.Type.FRAME, byteArrayOf(6), 6) }
    }

    @Test fun `queue bytes and total queued age are bounded and close discards everything`() {
        var now = 0L
        val queue = BoundedVideoQueue { now }
        queue.offer(SecureLink.Type.CONFIG, ByteArray(SecureLink.MAX_PAYLOAD))
        val packet = checkNotNull(queue.poll())
        assertThrows(IllegalStateException::class.java) { queue.offer(SecureLink.Type.FRAME, byteArrayOf(1), 1) }
        queue.complete(packet)
        queue.offer(SecureLink.Type.FRAME, byteArrayOf(1), 1)
        now = 200_000_000
        assertThrows(IllegalStateException::class.java) { queue.poll() }
        queue.close(); assertNull(queue.poll())
    }
}
