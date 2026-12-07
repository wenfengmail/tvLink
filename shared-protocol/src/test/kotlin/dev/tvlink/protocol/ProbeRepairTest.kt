package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ProbeRepairTest {
    @Test fun `only one callback for the current request enables input BitsUT`() {
        val run = TargetReadiness(9)
        val unexpected = { error("Input reached an inactive target") }
        assertEquals(TargetReadiness.InputResult.IGNORED, run.dispatch(9, unexpected))
        assertFalse(run.firstFrame(8, 19, 20))
        assertFalse(run.firstFrame(0, 19, 20))
        assertTrue(run.firstFrame(9, 19, 20))
        assertFalse(run.firstFrame(9, 19, 20))
        assertEquals(TargetReadiness.InputResult.IGNORED, run.dispatch(8, unexpected))
        assertEquals(TargetReadiness.InputResult.ACCEPTED, run.dispatch(9) { true })
        run.stop()
        assertFalse(run.firstFrame(9, 19, 20))
        assertEquals(TargetReadiness.InputResult.IGNORED, run.dispatch(9, unexpected))
        val next = TargetReadiness(10)
        assertFalse(next.firstFrame(9, 19, 20))
        assertFalse(next.firstFrame(10, 20, 20))
        assertFalse(next.firstFrame(10, 21, 20))
        assertEquals(TargetReadiness.InputResult.IGNORED, next.dispatch(9, unexpected))
    }

    @Test fun `failed shell cancellation closes input and makes one cleanup attempt BitsUT`() {
        val run = TargetReadiness(15)
        val gesture = TargetGesture()
        val calls = mutableListOf<Pair<Int, Control>>()
        val display = 37
        fun inject(id: Int, event: Control): Boolean {
            calls += id to event
            return event != Control.CANCEL
        }
        assertTrue(run.firstFrame(15, 19, 20))
        assertEquals(TargetReadiness.InputResult.ACCEPTED, run.dispatch(15) {
            gesture.dispatch(display, Control.DOWN) { inject(display, it) }
        })
        assertEquals(TargetReadiness.InputResult.REJECTED, run.dispatch(15) {
            gesture.dispatch(display, Control.CANCEL) { inject(display, it) }
        })
        assertTrue(gesture.down)
        assertFalse(gesture.cancel(display) { inject(display, it) })
        assertFalse(gesture.down)
        assertTrue(gesture.cancel(display) { error("Cleanup must not inject twice") })
        assertEquals(TargetReadiness.InputResult.IGNORED, run.dispatch(15) { error("Rejected target still accepted input") })
        assertEquals(listOf(display to Control.DOWN, display to Control.CANCEL, display to Control.CANCEL), calls)
    }

    @Test fun `uncertain down is cleared without display zero fallback BitsUT`() {
        val gesture = TargetGesture()
        assertFalse(gesture.dispatch(0, Control.DOWN) { error("Primary display injection") })
        assertFalse(gesture.dispatch(-1, Control.BACK) { error("Invalid display injection") })
        assertThrows(IllegalStateException::class.java) { gesture.dispatch(12, Control.DOWN) { error("Uncertain injection") } }
        assertTrue(gesture.down)
        assertFalse(gesture.cancel(0) { error("Primary display cancellation") })
        assertFalse(gesture.down)
        assertFalse(gesture.dispatch(12, Control.MOVE) { error("Residual move") })
    }

    @Test fun `size record describes reported codec output not requested frame rate BitsUT`() {
        val reported = ProbeMedia.Size(1920, 1080)
        assertEquals(8, reported.encode().size)
        assertEquals(reported, ProbeMedia.parseSize(reported.encode()))
        assertThrows(IllegalArgumentException::class.java) { ProbeMedia.parseSize(ProbeMedia.Size(1280, 720).encode()) }
    }

    @Test fun `first frame acknowledgement travels as an authenticated request record BitsUT`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { listener ->
            val worker = Executors.newSingleThreadExecutor()
            val code = ByteArray(16) { 12 }
            try {
                val tv = worker.submit {
                    SecureLink.authenticate(listener.accept(), code, phone = false).use {
                        val launch = it.read()
                        assertEquals(SecureLink.Type.START, launch.type)
                        it.write(SecureLink.Type.FIRST_FRAME, launch.request)
                        it.write(SecureLink.Type.INPUT, launch.request, TargetInput(Control.BACK).encode())
                    }
                }
                Socket(listener.inetAddress, listener.localPort).use { socket ->
                    SecureLink.authenticate(socket, code, phone = true).use { phone ->
                        val run = TargetReadiness(21)
                        phone.write(SecureLink.Type.START, 21, ProbeMedia.Size(1920, 1080).encode())
                        assertFalse(run.ready(21))
                        val first = phone.read()
                        assertEquals(SecureLink.Type.FIRST_FRAME, first.type)
                        assertTrue(first.bytes.isEmpty())
                        assertTrue(run.firstFrame(first.request, 19, 20))
                        val input = phone.read()
                        assertEquals(SecureLink.Type.INPUT, input.type)
                        assertTrue(run.ready(input.request))
                    }
                }
                tv.get(3, TimeUnit.SECONDS)
            } finally { worker.shutdownNow() }
        }
    }

    @Test(timeout = 5000) fun `read deadline records a fresh interval and does not reuse last record metrics`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { listener ->
            val worker = Executors.newSingleThreadExecutor()
            val finish = java.util.concurrent.CountDownLatch(1)
            val code = ByteArray(16) { 3 }
            try {
                val peer = worker.submit {
                    SecureLink.authenticate(listener.accept(), code, phone = false).use {
                        it.write(SecureLink.Type.PING)
                        check(finish.await(3, TimeUnit.SECONDS))
                    }
                }
                Socket(listener.inetAddress, listener.localPort).use { socket ->
                    SecureLink.authenticate(socket, code, phone = true).use { link ->
                        val timing = SecureLink.ReadTiming()
                        assertEquals(SecureLink.Type.PING, link.read(timing).type)
                        val earlier = timing.startNs
                        assertTrue(timing.recordBytes >= 25 && timing.decryptNs >= 0)
                        socket.soTimeout = 150
                        assertThrows(SocketTimeoutException::class.java) { link.read(timing) }
                        assertTrue(timing.startNs > earlier)
                        assertTrue(timing.readNs in TimeUnit.MILLISECONDS.toNanos(125)..TimeUnit.SECONDS.toNanos(3))
                        assertEquals(-1, timing.recordBytes)
                        assertEquals(-1L, timing.decryptNs)
                        assertEquals(-1L, timing.copyNs)
                    }
                }
                finish.countDown()
                peer.get(3, TimeUnit.SECONDS)
            } finally { worker.shutdownNow() }
        }
    }

    @Test(timeout = 5000) fun `actual blocked socket write is closed by the watchdog BitsUT`() {
        ServerSocket().use { listener ->
            listener.receiveBufferSize = 1024
            listener.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
            Socket().use { writer ->
                writer.sendBufferSize = 1024
                writer.connect(listener.localSocketAddress)
                listener.accept().use { unread ->
                    val bytes = ByteArray(SecureLink.MAX_PAYLOAD)
                    var outcome = ""
                    var elapsed = 0L
                    assertThrows(SocketTimeoutException::class.java) {
                        SocketWriteDeadline(writer, millis = 150).write({ _, ns, result ->
                            elapsed = ns
                            outcome = result
                        }) { repeat(8) { writer.getOutputStream().write(bytes) } }
                    }
                    assertEquals("deadline", outcome)
                    assertTrue(elapsed in TimeUnit.MILLISECONDS.toNanos(150)..TimeUnit.SECONDS.toNanos(3))
                    assertTrue(writer.isClosed)
                    assertFalse(unread.isClosed)
                }
            }
        }
    }
}
