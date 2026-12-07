package dev.tvlink.phone

import dev.tvlink.protocol.TargetReadiness
import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TargetStopGateTest {
    private class ControlPair : AutoCloseable {
        val server = java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())
        val pool = Executors.newCachedThreadPool()
        val phone: dev.tvlink.protocol.SecureLink
        val tv: dev.tvlink.protocol.SecureLink
        init {
            val code = dev.tvlink.protocol.SecureLink.newCode()
            val pending = pool.submit<dev.tvlink.protocol.SecureLink> {
                dev.tvlink.protocol.SecureLink.authenticate(server.accept(), code, false)
            }
            phone = dev.tvlink.protocol.SecureLink.authenticate(java.net.Socket(server.inetAddress, server.localPort), code, true)
            tv = pending.get(2, TimeUnit.SECONDS)
            code.fill(0)
        }
        override fun close() { phone.close(); tv.close(); server.close(); pool.shutdownNow() }
    }

    @Test(timeout = 10000) fun `normal intent and cleanup control survive unread video and abort writer BitsUT`() {
        ControlPair().use { control ->
            val admitted = java.util.concurrent.CompletableFuture<dev.tvlink.protocol.SecureLink>()
            dev.tvlink.protocol.VideoListener(control.tv.sessionId, 22, { true }, { admitted.complete(it) },
                { admitted.completeExceptionally(it) }).use { listener ->
                listener.start()
                listener.offer.connect(java.net.Socket().apply { sendBufferSize = 1024 },
                    java.net.InetAddress.getLoopbackAddress(), 5000).use { video ->
                    admitted.get(2, TimeUnit.SECONDS).use { unread ->
                        val started = CountDownLatch(1)
                        val writer = control.pool.submit {
                            started.countDown()
                            try {
                                repeat(32) { video.write(dev.tvlink.protocol.SecureLink.Type.FRAME, 22,
                                    ByteArray(dev.tvlink.protocol.SecureLink.MAX_PAYLOAD), it + 1L) }
                                fail("unread media accepted all writes")
                            } catch (_: java.io.IOException) { /* Actual close/deadline, not a fake writer. */ }
                        }
                        assertTrue(started.await(1, TimeUnit.SECONDS))
                        control.phone.write(dev.tvlink.protocol.SecureLink.Type.PING)
                        assertEquals(dev.tvlink.protocol.SecureLink.Type.PING, control.tv.read().type)
                        assertFalse(writer.isDone)
                        val gate = TargetStopGate()
                        val start = System.nanoTime()
                        gate.stop(null, {}, {
                            control.phone.write(dev.tvlink.protocol.SecureLink.Type.TARGET_EXITING, 22)
                        }, { video.close() }, {})
                        val elapsed = System.nanoTime() - start
                        assertTrue("control stop waited on video: $elapsed", elapsed < 200_000_000L)
                        val intent = control.tv.read()
                        assertEquals(dev.tvlink.protocol.SecureLink.Type.TARGET_EXITING, intent.type)
                        assertEquals(22L, intent.request)
                        assertTrue(intent.bytes.isEmpty())
                        unread.close()
                        writer.get(1, TimeUnit.SECONDS)
                        control.phone.write(dev.tvlink.protocol.SecureLink.Type.RETURN, 22)
                        assertEquals(dev.tvlink.protocol.SecureLink.Type.RETURN, control.tv.read().type)
                        control.tv.write(dev.tvlink.protocol.SecureLink.Type.PING)
                        assertEquals(dev.tvlink.protocol.SecureLink.Type.PING, control.phone.read().type)
                        println("loopback normalStopNs=$elapsed budgetMs=200 videoAborted=true controlAfterCleanup=true liveDevices=0")
                    }
                }
            }
        }
    }

    @Test fun `normal source exit revokes ready before intent then closes media BitsUT`() {
        val gate = TargetStopGate()
        val readiness = TargetReadiness(21)
        assertFalse(readiness.firstFrame(20, 0, 100))
        assertTrue(readiness.firstFrame(21, 0, 100))
        assertEquals(TargetReadiness.InputResult.ACCEPTED, readiness.dispatch(21) { true })
        val events = mutableListOf<String>()
        gate.stop(null, {
            readiness.stop(); events += "revoke"
        }, {
            assertTrue(gate.ended)
            assertFalse(readiness.ready(21))
            assertFalse(readiness.firstFrame(21, 1, 100))
            assertEquals(TargetReadiness.InputResult.IGNORED, readiness.dispatch(21) { fail("late input"); true })
            events += "intent"
        }, { events += "video-close" }, { events += "exiting" })
        assertEquals(listOf("revoke", "intent", "video-close", "exiting"), events)
        assertNull(gate.error)
    }

    @Test fun `unexpected failure never advertises normal and first cause wins BitsUT`() {
        val gate = TargetStopGate()
        var closed = 0
        var published = 0
        gate.stop("video failure", {}, { fail("normal intent on fault") }, { closed++ }, { published++ })
        gate.stop(null, { fail("repeat revoke") }, { fail("repeat intent") }, { closed++ }, { published++ })
        assertEquals("video failure", gate.error)
        assertEquals(1, closed)
        assertEquals(1, published)
    }

    @Test fun `failed intent always closes media without success publication BitsUT`() {
        val gate = TargetStopGate()
        val events = mutableListOf<String>()
        assertThrows(SocketTimeoutException::class.java) {
            gate.stop(null, { events += "revoke" }, { throw SocketTimeoutException() },
                { events += "video-close" }, { events += "exiting" })
        }
        assertEquals(listOf("revoke", "video-close", "exiting"), events)
        assertTrue(gate.ended)
    }

    @Test(timeout = 5000) fun `late writer close waits for intent but intent never waits for video BitsUT`() {
        val gate = TargetStopGate()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closing = CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val stop = pool.submit {
                gate.stop(null, {}, { entered.countDown(); check(release.await(2, TimeUnit.SECONDS)) },
                    { closing.countDown(); calls.incrementAndGet() }, {})
            }
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            val lateWriter = pool.submit { gate.stop(null, {}, { fail("duplicate intent") }, { calls.incrementAndGet() }, {}) }
            assertEquals(1L, closing.count)
            release.countDown()
            stop.get(1, TimeUnit.SECONDS); lateWriter.get(1, TimeUnit.SECONDS)
            assertEquals(1, calls.get())
        } finally { release.countDown(); pool.shutdownNow() }
    }
}
