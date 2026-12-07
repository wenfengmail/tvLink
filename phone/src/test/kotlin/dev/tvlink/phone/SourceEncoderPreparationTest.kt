package dev.tvlink.phone

import dev.tvlink.protocol.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

class SourceEncoderPreparationTest {
    private fun started() = SourceEncoderPreparation(8_000).also { it.startAndLaunch({}, {}) }
    private fun wait(p: SourceEncoderPreparation, now: () -> Long = { 0 }, active: () -> Boolean = { true },
                     auth: () -> Boolean = { true }, terminal: () -> Boolean = { false },
                     ready: () -> Boolean = { false }, drain: () -> Unit = {}) =
        p.awaitBoundary(active, auth, now, terminal, ready, drain)

    @Test fun `encoder starts before attached source can post`() {
        val order = mutableListOf<String>()
        assertEquals(41, SourceEncoderPreparation(8_000).startAndLaunch({ order += "start" }) {
            order += "launch"; 41
        })
        assertEquals(listOf("start", "launch"), order)
    }
    @Test fun `no ready preparation consumes beyond five outputs without admitting video`() {
        var ns = 0L
        val queue = RecoveringVideoQueue { ns }
        val p = started()
        var drains = 0
        assertTrue(wait(p, ready = { drains == 60 }, drain = {
            ++drains; p.discarded(); ns += 16_666_667
            assertNull(queue.poll()); assertFalse(queue.takeSync())
        }))
        assertEquals(60, drains); assertEquals(60L, p.discardedAus)
        assertNull(queue.poll())
    }
    @Test fun `preparation has no initial IDR timeout even after 1500ms`() {
        var ns = 0L
        val q = RecoveringVideoQueue { ns }
        ns = 7_999_000_000L
        q.tick(); assertNull(q.poll()); assertFalse(q.takeSync())
        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0x1e)
        val pps = byteArrayOf(0, 0, 0, 1, 0x68, 1)
        q.start(ProbeMedia.Size(1920, 1080).encode(), ProbeMedia.config(sps, pps))
        val start = checkNotNull(q.poll()); q.complete(start)
        ns += 1_499_999_999; q.tick()
        ns++; assertThrows(IllegalStateException::class.java) { q.tick() }
    }
    @Test fun `formal old PTS is rejected and only real new IDR publishes CONFIG and frame`() {
        val g = SourceFrameGate(9)
        val boundary = longArrayOf(2, 0, 1_010_000_000, 1_011_000_000, 1_801_010_000_000, 1_012_000_000)
        val source = SourcePostGate(10_123, 41)
        assertTrue(source.post(10_123, 41, 1920, 1080, 60_000, 0,
            boundary[2], boundary[3], boundary[4], boundary[5]))
        assertTrue(g.bind(9, source.boundary()))
        assertEquals(SourceFrameGate.Decision.BEFORE_POST, g.accept(9, 1_000_000, 1_020_000_000))
        assertEquals(SourceFrameGate.Decision.ACCEPT, g.accept(9, 1_015_000, 1_020_000_000))
        val q = RecoveringVideoQueue { 1_020_000_000 }
        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0x1e)
        val pps = byteArrayOf(0, 0, 0, 1, 0x68, 1)
        q.start(ProbeMedia.Size(1920, 1080).encode(), ProbeMedia.config(sps, pps))
        assertTrue(q.takeSync())
        val delta = byteArrayOf(0, 0, 1, 0x41, 2)
        q.offer(1, 1_015_000, delta, RecoveryVideo.kind(delta, 0))
        val start = checkNotNull(q.poll()); assertEquals(SecureLink.Type.START, start.type); q.complete(start)
        assertNull(q.poll())
        val idr = byteArrayOf(0, 0, 0, 1, 0x65, 1)
        assertThrows(IllegalArgumentException::class.java) { RecoveryVideo.kind(delta, 1) }
        assertEquals(SourceFrameGate.Decision.ACCEPT, g.accept(9, 1_016_000, 1_025_000_000))
        q.offer(2, 1_016_000, idr, RecoveryVideo.kind(idr, 1))
        val config = checkNotNull(q.poll()); assertEquals(SecureLink.Type.CONFIG, config.type); q.complete(config)
        val frame = checkNotNull(q.poll()); assertEquals(2L, RecoveryVideo.parseFrame(frame.bytes).frame.id)
        q.complete(frame); assertNull(q.poll())
        assertFalse(TargetReadiness(9).ready(9))
    }
    @Test fun `startup failure never launches source`() {
        var launched = false
        assertThrows(IllegalStateException::class.java) {
            SourceEncoderPreparation(8_000).startAndLaunch({ error("codec init") }) { launched = true }
        }
        assertFalse(launched)
    }
    @Test fun `launch failure propagates without another codec start`() {
        val p = SourceEncoderPreparation(8_000); var starts = 0
        assertThrows(IllegalStateException::class.java) { p.startAndLaunch({ starts++ }) { error("launch") } }
        assertThrows(IllegalStateException::class.java) { p.startAndLaunch({ starts++ }, {}) }
        assertEquals(1, starts)
    }
    @Test fun `cancel during preparing never reaches boundary`() {
        var active = true; val p = started()
        assertFalse(wait(p, active = { active }, drain = { p.discarded(); active = false }))
        assertEquals(1L, p.discardedAus)
    }
    @Test fun `cancel racing ready snapshot cannot bind`() {
        var active = true
        assertFalse(wait(started(), active = { active }, ready = { active = false; true }))
    }
    @Test fun `terminal and authorization loss stop preparation`() {
        assertThrows(IllegalStateException::class.java) { wait(started(), terminal = { true }) }
        assertThrows(IllegalStateException::class.java) { wait(started(), auth = { false }) }
    }
    @Test fun `eight seconds is not extended by drains or ready`() {
        var ms = 0L; val p = started()
        assertThrows(IllegalStateException::class.java) {
            wait(p, now = { ms }, ready = { ms == 8_000L }, drain = { ms += 1_000; p.discarded() })
        }
        assertEquals(8L, p.discardedAus)
    }
    @Test fun `ready call that consumes final deadline fails closed`() {
        var ms = 7_999L
        assertThrows(IllegalStateException::class.java) {
            wait(started(), now = { ms }, ready = { ms = 8_000; true })
        }
    }
    @Test fun `all codec preparation operations reject a second owner`() {
        val p = started(); val errors = AtomicReference<List<Throwable>>()
        Thread {
            errors.set(listOfNotNull(runCatching { p.discarded() }.exceptionOrNull(),
                runCatching { wait(p, ready = { true }) }.exceptionOrNull(),
                runCatching { p.startAndLaunch({}, {}) }.exceptionOrNull()))
        }.apply { start(); join() }
        assertEquals(3, errors.get().size)
        assertTrue(errors.get().all { it is IllegalStateException })
    }
    @Test fun `closed preparation rejects late drain and ready`() {
        val p = started(); p.close()
        assertThrows(IllegalStateException::class.java) { p.discarded() }
        assertThrows(IllegalStateException::class.java) { wait(p, ready = { true }) }
    }
    @Test fun `drain failure propagates and cannot report ready`() {
        assertThrows(IllegalStateException::class.java) { wait(started(), drain = { error("dequeue") }) }
    }
}
