package dev.tvlink.phone

import org.junit.Assert.*
import org.junit.Test

class CapturePathPolicyTest {
    private fun select(debug: Boolean = true, explicit: Boolean = false, paired: Boolean = true,
                       loopback: Boolean = false, context: Boolean = true, auth: Boolean = true,
                       source: Boolean = false) = CapturePathPolicy.select(debug, explicit, paired, loopback, context, auth, source)

    @Test fun `normal authenticated capture works without extras`() {
        assertEquals(CapturePathPolicy.Selection(true, false), select())
    }
    @Test fun `release capture ignores diagnostic extras`() {
        for (extra in listOf(false, true)) assertEquals(CapturePathPolicy.Selection(true, false), select(debug = false, explicit = extra))
    }
    @Test fun `explicit debug selects evidence independently`() {
        assertEquals(CapturePathPolicy.Selection(true, true), select(explicit = true))
    }
    @Test fun `unpaired and loopback keep legacy path`() {
        for (extra in listOf(false, true)) {
            assertEquals(CapturePathPolicy.Selection(false, false), select(explicit = extra, paired = false))
            assertEquals(CapturePathPolicy.Selection(false, false), select(explicit = extra, loopback = true))
        }
    }
    @Test fun `missing context rejects instead of fallback`() {
        assertThrows(IllegalStateException::class.java) { select(context = false) }
    }
    @Test fun `missing authorization rejects instead of fallback`() {
        assertThrows(IllegalStateException::class.java) { select(auth = false) }
    }
    @Test fun `test source retains explicit debug GPU requirement`() {
        assertEquals(CapturePathPolicy.Selection(false, false), select(source = true))
        assertEquals(CapturePathPolicy.Selection(true, true), select(source = true, explicit = true))
        assertThrows(IllegalStateException::class.java) { select(source = true, debug = false) }
        assertThrows(IllegalStateException::class.java) { select(source = true, loopback = true) }
    }
    @Test fun `disabled diagnostics never allocate even on failure path`() {
        var calls = 0
        repeat(3) { assertNull(CapturePathPolicy.optionalDiagnostics(false) { calls++; error("No evidence") }) }
        assertEquals(0, calls)
    }
    @Test fun `optional evidence failure leaves runtime owner lifecycle independent`() {
        val state = GpuCaptureState(1, false)
        assertNull(CapturePathPolicy.optionalDiagnostics(true) { error("Writer unavailable") })
        assertTrue(state.startTarget(1, true))
        state.cancel()
        assertFalse(state.startTarget(1, true))
    }
    @Test fun `enabled evidence creates once and returns original resource`() {
        val resource = Any(); var calls = 0
        assertSame(resource, CapturePathPolicy.optionalDiagnostics(true) { calls++; resource })
        assertEquals(1, calls)
    }
}
