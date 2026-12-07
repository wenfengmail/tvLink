package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test
import java.io.EOFException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Real TCP, two-way HMAC proof, fresh directional AES-GCM and control/video isolation.
 * AVC bytes are public test NALs. No Android decoder/panel or live device is claimed here. */
class MediaRebindSocketTest {
    private val loopback = InetAddress.getLoopbackAddress()
    private val config = ProbeMedia.config(byteArrayOf(0, 0, 0, 1, 0x67, 1), byteArrayOf(0, 0, 0, 1, 0x68, 1))
    private val idr = byteArrayOf(0, 0, 0, 1, 0x65, 1)
    private val delta = byteArrayOf(0, 0, 0, 1, 0x41, 1)
    private class Pair : AutoCloseable {
        val pool = Executors.newCachedThreadPool()
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val phone: SecureLink
        val tv: SecureLink
        init {
            val code = SecureLink.newCode()
            val remote = pool.submit<SecureLink> { SecureLink.authenticate(server.accept(), code, false) }
            phone = SecureLink.authenticate(Socket(server.inetAddress, server.localPort), code, true)
            tv = remote.get(2, TimeUnit.SECONDS); code.fill(0)
        }
        override fun close() { phone.close(); tv.close(); server.close(); pool.shutdownNow() }
    }
    private fun active(session: String, coordinator: Boolean) = MediaRebindState(session, 19, coordinator).also {
        assertTrue(it.configIdr(1, true)); assertTrue(it.firstFrame(it.binding))
    }
    private fun assertPing(pair: Pair) {
        pair.phone.write(SecureLink.Type.PING)
        assertEquals(SecureLink.Type.PING, pair.tv.read().type)
        pair.tv.write(SecureLink.Type.PING)
        assertEquals(SecureLink.Type.PING, pair.phone.read().type)
    }
    private fun key(peer: SecureLink, direction: String): ByteArray {
        val cipher = SecureLink::class.java.getDeclaredField(direction).apply { isAccessible = true }.get(peer)
        return (cipher.javaClass.getDeclaredField("secret").apply { isAccessible = true }.get(cipher) as javax.crypto.spec.SecretKeySpec).encoded
    }

    /** EOF precedes authenticate's finally cleanup; observe cleanup before opening another attempt. */
    private fun awaitRejectedAttemptsReleased(listener: VideoListener) {
        val slots = VideoListener::class.java.getDeclaredField("slots").apply { isAccessible = true }
            .get(listener) as Semaphore
        val attempts = VideoListener::class.java.getDeclaredField("attempts").apply { isAccessible = true }
            .get(listener) as Set<*>
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
        while (slots.availablePermits() != 2 || attempts.isNotEmpty()) {
            if (System.nanoTime() >= deadline) {
                fail("rejected attempts not fully released within 1s: permits=${slots.availablePermits()} attempts=${attempts.size}")
            }
            Thread.yield()
        }
    }

    @Test(timeout = 15000) fun `EOF fresh rebind has real config IDR current firstframe and rejects old capability BitsUT`() {
        Pair().use { pair ->
            val phoneState = active(pair.phone.sessionId, false)
            val tvState = active(pair.tv.sessionId, true)
            val oldToken = tvState.binding
            val oldAccepted = CompletableFuture<SecureLink>()
            VideoListener(pair.tv.sessionId, 19, { tvState.generation(1) }, { oldAccepted.complete(it) }, { oldAccepted.completeExceptionally(it) }).use { old ->
                val oldCapability = old.offer.secretForConnection()
                old.start()
                val oldSocket = Socket()
                val oldPhone = old.offer.connect(oldSocket, loopback, 5000)
                oldAccepted.get(2, TimeUnit.SECONDS).use { oldTv ->
                    val oldSend = key(oldPhone, "send"); val oldReceive = key(oldPhone, "receive")
                    val readerEntered = CountDownLatch(1)
                    val eof = pair.pool.submit<Boolean> { readerEntered.countDown(); try { oldTv.read(); false } catch (_: EOFException) { true } }
                    assertTrue(readerEntered.await(1, TimeUnit.SECONDS)); oldPhone.close()
                    assertTrue(eof.get(2, TimeUnit.SECONDS))
                    assertPing(pair)
                    val failure = oldToken.copy(cause = MediaBinding.Cause.WRITE)
                    assertEquals(MediaRebindState.Decision.START, phoneState.failure(failure, true, true))
                    pair.phone.write(SecureLink.Type.MEDIA_REBIND_REQUEST, 19, failure.encode())
                    val report = pair.tv.read(); assertEquals(SecureLink.Type.MEDIA_REBIND_REQUEST, report.type)
                    assertEquals(MediaRebindState.Decision.START, tvState.failure(MediaBinding.parse(report.bytes), true, true))
                    assertEquals(MediaRebindState.Decision.MERGED, tvState.failure(oldToken.copy(cause = MediaBinding.Cause.EOF), true, true))
                    val token = tvState.binding
                    assertTrue(tvState.resourcesReleased(token, true)); assertTrue(tvState.offered(token))
                    val accepted = CompletableFuture<SecureLink>()
                    VideoListener(token.session, token.request, { tvState.matches(token) }, {
                        assertTrue(tvState.bound(token)); accepted.complete(it)
                    }, { accepted.completeExceptionally(it) }, token.generation, token.cause).use { fresh ->
                        val freshCapability = fresh.offer.secretForConnection()
                        assertFalse(oldCapability.contentEquals(freshCapability))
                        fresh.start()
                        // Same address and a previously valid secret must not claim the fresh listener.
                        assertThrows(java.io.IOException::class.java) {
                            SecureLink.authenticate(Socket(loopback, fresh.offer.port), oldCapability, true)
                        }
                        assertFalse(accepted.isDone); assertTrue(tvState.matches(token))
                        // Even the fresh capability cannot authenticate a stale generation's VIDEO_BIND.
                        SecureLink.authenticate(Socket(loopback, fresh.offer.port), freshCapability, true).use { attacker ->
                            attacker.write(SecureLink.Type.VIDEO_BIND, 19, oldToken.encode())
                            assertThrows(java.io.IOException::class.java) { attacker.read() }
                        }
                        awaitRejectedAttemptsReleased(fresh)
                        assertFalse(accepted.isDone)
                        pair.tv.write(SecureLink.Type.MEDIA_REBIND_OFFER, 19, fresh.offer.encode())
                        val offerRecord = pair.phone.read()
                        val offer = VideoOffer.parseRebind(offerRecord.bytes, pair.phone.sessionId, 19)
                        try {
                            assertEquals(token, offer.mediaBinding)
                            assertTrue(phoneState.adopt(token, true, true))
                            assertFalse(phoneState.adopt(token, true, true))
                            assertTrue(phoneState.resourcesReleased(token, true)); assertTrue(phoneState.offered(token))
                            offer.connect(Socket(), loopback, 5000).use { newPhone ->
                                accepted.get(2, TimeUnit.SECONDS).use { newTv ->
                                    assertTrue(phoneState.bound(token)); assertTrue(phoneState.ready(token))
                                    pair.phone.write(SecureLink.Type.MEDIA_REBIND_READY, 19, token.encode())
                                    assertTrue(tvState.ready(MediaBinding.parse(pair.tv.read().bytes)))
                                    val freshSend = key(newPhone, "send"); val freshReceive = key(newPhone, "receive")
                                    assertFalse(freshSend.contentEquals(freshReceive))
                                    for (newKey in listOf(freshSend, freshReceive)) for (oldKey in listOf(oldSend, oldReceive))
                                        assertFalse(newKey.contentEquals(oldKey))
                                    val queue = RecoveringVideoQueue()
                                    val receiver = RecoveryReceiver()
                                    queue.start(ProbeMedia.Size(1920, 1080).encode(), config)
                                    assertTrue(queue.takeSync())
                                    queue.offer(80, 80, delta, RecoveryVideo.Kind.DELTA)
                                    queue.offer(81, 81, idr, RecoveryVideo.Kind.IDR)
                                    var frames = 0
                                    while (true) {
                                        val packet = queue.poll() ?: break
                                        newPhone.write(packet.type, 19, packet.bytes, packet.frame)
                                        val msg = newTv.read()
                                        when (msg.type) {
                                            SecureLink.Type.START -> assertTrue(ProbeMedia.parseSize(msg.bytes).isProbeSize())
                                            SecureLink.Type.CONFIG -> receiver.config(msg.bytes)
                                            SecureLink.Type.FRAME -> {
                                                val record = RecoveryVideo.parseFrame(msg.bytes)
                                                assertTrue(receiver.frame(record)); assertEquals(81L, record.frame.id)
                                                assertTrue(tvState.configIdr(2, record.kind == RecoveryVideo.Kind.IDR))
                                                assertTrue(phoneState.configIdr(2, record.kind == RecoveryVideo.Kind.IDR)); frames++
                                            }
                                            else -> fail("unexpected media")
                                        }
                                        queue.complete(packet)
                                    }
                                    assertEquals(1, frames); assertFalse(tvState.input(token)); assertFalse(phoneState.input(token))
                                    // Pure callback gate only: this does not simulate or claim Android rendering.
                                    assertFalse(tvState.firstFrame(oldToken)); assertTrue(tvState.firstFrame(token))
                                    pair.tv.write(SecureLink.Type.MEDIA_FIRST_FRAME, 19, token.encode())
                                    assertTrue(phoneState.firstFrame(MediaBinding.parse(pair.phone.read().bytes)))
                                    assertFalse(phoneState.input(oldToken)); assertTrue(phoneState.input(token))
                                    assertFalse(tvState.callback(1)); assertPing(pair)
                                    pair.tv.write(SecureLink.Type.END, 19, token.encode())
                                    val end = pair.phone.read(); assertEquals(SecureLink.Type.END, end.type)
                                    assertTrue(phoneState.end(MediaBinding.parse(end.bytes)))
                                    pair.phone.write(SecureLink.Type.END_ACK, 19, end.bytes)
                                    val ack = pair.tv.read(); assertEquals(SecureLink.Type.END_ACK, ack.type)
                                    assertTrue(tvState.end(MediaBinding.parse(ack.bytes)))
                                    assertFalse(tvState.callback(2)); assertFalse(phoneState.input(token))
                                    queue.close(); receiver.close()
                                    freshSend.fill(0); freshReceive.fill(0)
                                }
                            }
                        } finally { offer.erase() }
                        freshCapability.fill(0)
                    }
                    oldSend.fill(0); oldReceive.fill(0)
                }
                oldCapability.fill(0)
            }
        }
    }

    @Test(timeout = 15000) fun `unread secure media reaches unchanged write deadline while PING RETURN and END progress BitsUT`() {
        Pair().use { pair ->
            val state = active(pair.tv.sessionId, true); val accepted = CompletableFuture<SecureLink>()
            VideoListener(pair.tv.sessionId, 19, { true }, { accepted.complete(it) }, { accepted.completeExceptionally(it) }).use { listener ->
                listener.start()
                val socket = Socket().apply { sendBufferSize = 1024 }
                listener.offer.connect(socket, loopback, 5000).use { video ->
                    accepted.get(2, TimeUnit.SECONDS).use {
                        val entered = CountDownLatch(1)
                        val writer = pair.pool.submit<SecureLink.WriteMetric> {
                            var metric: SecureLink.WriteMetric? = null
                            entered.countDown()
                            assertThrows(SocketTimeoutException::class.java) {
                                repeat(32) { video.write(SecureLink.Type.FRAME, 19, ByteArray(SecureLink.MAX_PAYLOAD), it + 1L) { m -> metric = m } }
                            }
                            checkNotNull(metric)
                        }
                        assertTrue(entered.await(1, TimeUnit.SECONDS))
                        val control = pair.pool.submit {
                            assertPing(pair)
                            pair.phone.write(SecureLink.Type.RETURN, 19)
                            assertEquals(SecureLink.Type.RETURN, pair.tv.read().type)
                            pair.tv.write(SecureLink.Type.END, 19, state.binding.encode())
                            assertTrue(state.end(MediaBinding.parse(pair.phone.read().bytes)))
                        }
                        control.get(1, TimeUnit.SECONDS)
                        val metric = writer.get(4, TimeUnit.SECONDS)
                        assertEquals("deadline", metric.outcome)
                        assertTrue(metric.elapsedNs >= 750_000_000L && metric.elapsedNs < 2_000_000_000L)
                        assertTrue(socket.isClosed); assertPing(pair)
                        assertEquals(MediaRebindState.Decision.REJECTED, state.failure(state.binding.copy(cause = MediaBinding.Cause.WRITE), true, true))
                        println("rebind loopback mediaWriteDeadline=failed controlPingReturnEnd=success budgetMs=750 live=false")
                    }
                }
            }
        }
    }

    @Test(timeout = 15000) fun `corrupt encrypted media rejected and only its generation can request fresh binding BitsUT`() {
        Pair().use { pair ->
            val state = active(pair.tv.sessionId, true); val token = state.binding
            val accepted = CompletableFuture<SecureLink>()
            VideoListener(token.session, 19, { true }, { accepted.complete(it) }, { accepted.completeExceptionally(it) }).use { listener ->
                listener.start(); val socket = Socket()
                listener.offer.connect(socket, loopback, 5000).use {
                    accepted.get(2, TimeUnit.SECONDS).use { tv ->
                        java.io.DataOutputStream(socket.getOutputStream()).apply { writeInt(32); write(ByteArray(32)); flush() }
                        assertThrows(javax.crypto.AEADBadTagException::class.java) { tv.read() }
                        assertPing(pair)
                        assertEquals(MediaRebindState.Decision.START, state.failure(token.copy(cause = MediaBinding.Cause.DECODER), true, true))
                        assertEquals(2L, state.binding.generation)
                        assertFalse(state.callback(1)); assertFalse(state.firstFrame(token))
                    }
                }
            }
        }
    }
    @Test(timeout = 15000) fun `real write deadline admits a fresh capability and sends config IDR without touching control BitsUT`() {
        Pair().use { pair ->
            val state = active(pair.tv.sessionId, true); val old = state.binding
            val accepted = CompletableFuture<SecureLink>()
            VideoListener(old.session, 19, { state.generation(1) }, { accepted.complete(it) }, { accepted.completeExceptionally(it) }).use { listener ->
                val oldCap = listener.offer.secretForConnection(); listener.start()
                val socket = Socket().apply { sendBufferSize = 1024 }
                listener.offer.connect(socket, loopback, 5000).use { broken ->
                    accepted.get(2, TimeUnit.SECONDS).use { unread ->
                        val writing = pair.pool.submit {
                            assertThrows(SocketTimeoutException::class.java) {
                                repeat(32) { broken.write(SecureLink.Type.FRAME, 19, ByteArray(SecureLink.MAX_PAYLOAD), it + 1L) }
                            }
                        }
                        assertPing(pair); writing.get(4, TimeUnit.SECONDS)
                        unread.close(); assertTrue(socket.isClosed)
                        assertEquals(MediaRebindState.Decision.START, state.failure(old.copy(cause = MediaBinding.Cause.WRITE), true, true))
                        val token = state.binding
                        state.resourcesReleased(token, true); state.offered(token)
                        val freshAccepted = CompletableFuture<SecureLink>()
                        VideoListener(token.session, 19, { state.matches(token) }, { state.bound(token); freshAccepted.complete(it) },
                            { freshAccepted.completeExceptionally(it) }, token.generation, token.cause).use { fresh ->
                            fresh.start()
                            assertThrows(java.io.IOException::class.java) { SecureLink.authenticate(Socket(loopback, fresh.offer.port), oldCap, true) }
                            awaitRejectedAttemptsReleased(fresh)
                            pair.tv.write(SecureLink.Type.MEDIA_REBIND_OFFER, 19, fresh.offer.encode())
                            val offer = VideoOffer.parseRebind(pair.phone.read().bytes, token.session, 19)
                            try {
                                offer.connect(Socket(), loopback, 5000).use { phone ->
                                    freshAccepted.get(2, TimeUnit.SECONDS).use { tv ->
                                        pair.phone.write(SecureLink.Type.MEDIA_REBIND_READY, 19, token.encode())
                                        assertTrue(state.ready(MediaBinding.parse(pair.tv.read().bytes)))
                                        val receiver = RecoveryReceiver()
                                        phone.write(SecureLink.Type.CONFIG, 19, RecoveryVideo.config(1, config))
                                        receiver.config(tv.read().bytes)
                                        phone.write(SecureLink.Type.FRAME, 19, RecoveryVideo.frame(1, 90, 90, idr, RecoveryVideo.Kind.IDR))
                                        val frame = RecoveryVideo.parseFrame(tv.read().bytes)
                                        assertTrue(receiver.frame(frame)); assertTrue(state.configIdr(2, true))
                                        assertFalse(state.firstFrame(old)); assertTrue(state.firstFrame(token))
                                        assertTrue(state.input(token)); assertFalse(state.input(old)); assertPing(pair)
                                        receiver.close()
                                        println("rebind loopback actualWriteDeadline=failed freshConfigIdr=success oldCapability=rejected live=false")
                                    }
                                }
                            } finally { offer.erase() }
                        }
                    }
                }
                oldCap.fill(0)
            }
        }
    }
    @Test(timeout = 15000) fun `cancel fresh handshake rejects late offer proof ready and callback without reviving current BitsUT`() {
        Pair().use { pair ->
            val state = active(pair.tv.sessionId, true)
            state.failure(state.binding.copy(cause = MediaBinding.Cause.EOF), true, true); val token = state.binding
            state.resourcesReleased(token, true); state.offered(token)
            val admitted = AtomicBoolean()
            val listener = VideoListener(token.session, 19, { state.matches(token) }, { admitted.set(true); it.close() }, {}, token.generation, token.cause)
            val wire = listener.offer.encode(); listener.start()
            Socket(loopback, listener.offer.port).use { pending ->
                state.cancel(); listener.close(); pending.soTimeout = 1000
                try { assertEquals(-1, pending.getInputStream().read()) } catch (_: java.net.SocketException) { }
                assertFalse(admitted.get()); assertFalse(state.bound(token)); assertFalse(state.ready(token)); assertFalse(state.firstFrame(token))
                val offer = VideoOffer.parseRebind(wire, token.session, 19)
                assertThrows(java.io.IOException::class.java) { offer.connect(Socket(), loopback, 5000) }
                offer.erase(); assertPing(pair)
            }
        }
    }
    @Test(timeout = 15000) fun `fresh proof wrong session request generation cause binding never consumes legal listener BitsUT`() {
        Pair().use { pair ->
            val token = MediaBinding(pair.tv.sessionId, 19, 2, MediaBinding.Cause.EOF)
            val accepted = CompletableFuture<SecureLink>()
            VideoListener(token.session, 19, { true }, { accepted.complete(it) }, { accepted.completeExceptionally(it) }, 2, token.cause).use { listener ->
                val bytes = listener.offer.encode(); val cap = listener.offer.secretForConnection(); listener.start()
                assertThrows(IllegalArgumentException::class.java) { VideoOffer.parseRebind(bytes, "B".repeat(32), 19) }
                assertThrows(IllegalArgumentException::class.java) { VideoOffer.parseRebind(bytes, token.session, 20) }
                for (wrong in listOf(token.copy(session = "B".repeat(32)), token.copy(request = 20), token.copy(generation = 1), token.copy(cause = MediaBinding.Cause.WRITE))) {
                    SecureLink.authenticate(Socket(loopback, listener.offer.port), cap, true).use { peer ->
                        peer.write(SecureLink.Type.VIDEO_BIND, wrong.request, wrong.encode())
                        assertThrows(java.io.IOException::class.java) { peer.read() }
                    }
                    awaitRejectedAttemptsReleased(listener)
                    assertFalse(accepted.isDone)
                }
                VideoOffer.parseRebind(bytes, token.session, 19).let { offer ->
                    try { offer.connect(Socket(), loopback, 5000).use { accepted.get(2, TimeUnit.SECONDS).close() } }
                    finally { offer.erase() }
                }
                assertPing(pair); cap.fill(0)
            }
        }
    }
}
