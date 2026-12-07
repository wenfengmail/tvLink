package dev.tvlink.protocol

import dev.tvlink.protocol.SecureLink.Type
import dev.tvlink.protocol.WiredBytes.Direction.FORWARD
import dev.tvlink.protocol.WiredBytes.Direction.REVERSE
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class WiredBytesTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun `fixed budget is exactly 900 public slots and 15 MB in either direction`() {
        assertEquals(900, WiredBytes.SLOTS)
        assertEquals(15_000_000_000L, WiredBytes.SPAN_NS)
        assertEquals(750_000_000L, WiredBytes.WRITE_NS)
        val bytes = (1..WiredBytes.SLOTS).sumOf { DiagnosticLoad.size(it).toLong() }
        assertEquals(15_000_000L, bytes)
        assertEquals(30_000_000L, bytes * WiredBytes.Direction.entries.size)
        assertEquals(30, DiagnosticLoad.SECONDS)
        assertEquals(1800, DiagnosticLoad.RECORDS)
    }

    @Test fun `wire extension appends after the complete legacy ordinals`() {
        assertEquals(listOf("PING", "WALL", "LAUNCH", "START", "CONFIG", "FRAME", "INPUT", "RETURN", "ERROR", "FIRST_FRAME",
            "DIAGNOSTIC_OFFER", "DIAGNOSTIC_BEGIN", "DIAGNOSTIC", "DIAGNOSTIC_ACK"), Type.entries.take(14).map { it.name })
        assertEquals(14, Type.WIRED_BYTES_HELLO.ordinal)
    }

    @Test fun `local selection requires authenticated wired peer matching the exact profile and direction`() {
        val gate = WiredBytes.Gate(FORWARD)
        val hello = FORWARD.message(Type.WIRED_BYTES_HELLO)
        assertFalse(gate.claim(true) { error("no premature filesystem claim") })
        assertFalse(gate.begin(true))
        assertFalse(gate.mutual(false, true, hello))
        assertFalse(gate.mutual(true, false, hello))
        assertFalse(gate.mutual(true, true, REVERSE.message(Type.WIRED_BYTES_HELLO)))
        assertFalse(gate.mutual(true, true, hello.copy(bytes = byteArrayOf(2))))
        assertFalse(gate.mutual(true, true, hello.copy(type = Type.DIAGNOSTIC_BEGIN)))
        assertTrue(gate.mutual(true, true, hello))
        assertFalse(gate.claim(false) { error("route changed") })
        assertFalse(gate.claim(true) { false })
        assertTrue(gate.claim(true) { true })
        assertFalse(gate.claim(true) { error("duplicate claim") })
        assertFalse(gate.begin(false))
        assertTrue(gate.begin(true))
        assertFalse(gate.begin(true))
        gate.stop()
        assertFalse(gate.mutual(true, true, hello))
    }

    @Test fun `durable per direction claim cannot be repeated and reverse requires sealed forward cleanup`() {
        val files = tmp.newFolder()
        val old = files.resolve("probe013/phone-wired-1/claimed")
        old.parentFile.mkdirs()
        old.writeText("old")
        val quota = WiredBytes.Quota(files)
        assertNull(quota.claim(REVERSE))
        val pool = Executors.newFixedThreadPool(4)
        val forward = try {
            pool.invokeAll(List(8) { Callable { WiredBytes.Quota(files).claim(FORWARD) } }).mapNotNull { it.get() }.single()
        } finally { pool.shutdownNow() }
        assertNull(WiredBytes.Quota(files).claim(FORWARD))
        assertNull(quota.claim(REVERSE))
        // A partial close marker must not unlock the reverse slot.
        val terminal = forward.resolve("closed-v1")
        terminal.writeText("socket_closed=")
        forward.resolve("journal-v1.jsonl").writeText("fixture\n")
        assertNull(quota.claim(REVERSE))
        terminal.writeText("socket_closed=1\n")
        assertNotNull(quota.claim(REVERSE))
        assertNull(WiredBytes.Quota(files).claim(REVERSE))
        assertEquals("old", old.readText())
    }

    @Test fun `pacer emits an ideal full run and never emits at the exact deadline`() {
        val start = 100L
        var now = start
        val pace = WiredBytes.Pacer(start)
        val slots = generateSequence { pace.next({ now }) { now += it } }.toList()
        assertEquals((1..900).toList(), slots)
        assertTrue(pace.current(900, start + WiredBytes.SPAN_NS - 1))
        assertFalse(pace.current(900, start + WiredBytes.SPAN_NS))
        assertNull(pace.next({ start + WiredBytes.SPAN_NS }) { error("past deadline") })
    }

    @Test fun `after a stall only the current slot is eligible and no burst is replayed`() {
        var now = 0L
        val pace = WiredBytes.Pacer(0L)
        assertEquals(1, pace.next({ now }) { now += it })
        now = 800_000_000L
        assertEquals(49, pace.next({ now }) { now += it })
        assertFalse(pace.current(48, now))
        assertEquals(50, pace.next({ now }) { now += it })
        assertTrue(now >= 816_666_667L)
        now = WiredBytes.SPAN_NS
        assertNull(pace.next({ now }) { error("past deadline") })
    }

    @Test fun `verifier binds owner request type order and public contents`() {
        val owner = Any()
        val verifier = WiredBytes.Verifier(owner, REVERSE)
        fun record(slot: Int) = SecureLink.Message(Type.WIRED_BYTES_DATA, REVERSE.id, DiagnosticLoad.publicRecord(slot))
        assertFalse(verifier.accept(Any(), record(1)))
        assertFalse(verifier.accept(owner, record(1).copy(request = FORWARD.id)))
        assertFalse(verifier.accept(owner, record(1).copy(type = Type.FRAME)))
        assertFalse(verifier.accept(owner, record(1).copy(bytes = byteArrayOf(0))))
        assertFalse(verifier.accept(owner, record(1).apply { bytes[90] = 3 }))
        assertFalse(verifier.accept(owner, record(901)))
        assertTrue(verifier.accept(owner, record(2))) // A missed slot is not a replay.
        assertFalse(verifier.accept(owner, record(1)))
        assertFalse(verifier.accept(owner, record(2)))
        verifier.stop()
        assertFalse(verifier.accept(owner, record(3)))
        assertEquals(WiredBytes.Counts(1, 16667), verifier.counts)
    }
}
