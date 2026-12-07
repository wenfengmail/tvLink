package dev.tvlink.receiver

import org.junit.Assert.*
import org.junit.Test

class PairDebugOptInTest {
    private val token = "0123456789abcdef0123456789abcdef"
    private fun gate(debug: Boolean = true, present: Boolean = true, value: String? = token,
                     recreated: Boolean = false) = PairDebugOptIn(debug, present, value, recreated)

    @Test fun `explicit debug forwards exact token once`() {
        val g = gate()
        assertEquals(token, g.take())
        assertThrows(IllegalStateException::class.java) { g.take() }
    }
    @Test fun `absent extra keeps normal trusted and first pair launches unrecorded`() {
        val g = gate(present = false)
        assertNull(g.take()); g.invalidate(); assertNull(g.take())
    }
    @Test fun `release ignores even malformed present extra and recreation`() {
        for (value in listOf(null, "invalid", token)) {
            val g = gate(debug = false, value = value, recreated = true)
            assertNull(g.take()); g.invalidate(); assertNull(g.take())
        }
    }
    @Test fun `invalid explicit values never fall back to no trace`() {
        for (value in listOf(null, "", token.uppercase(), token + "0", token.drop(1), " " + token, token + "\n")) {
            assertThrows(IllegalStateException::class.java) { gate(value = value).take() }
        }
    }
    @Test fun `debug opted in recreation rejects even before engine consumption`() {
        assertThrows(IllegalStateException::class.java) { gate(recreated = true).take() }
    }
    @Test fun `normal recreation preserves normal flow`() {
        assertNull(gate(present = false, recreated = true).take())
    }
    @Test fun `cancel and pair failure burn pending selection`() {
        val g = gate(); g.invalidate()
        assertThrows(IllegalStateException::class.java) { g.take() }
    }
    @Test fun `engine failure or result cannot launch second session`() {
        val g = gate(); assertEquals(token, g.take()); g.invalidate()
        assertThrows(IllegalStateException::class.java) { g.take() }
    }
    @Test fun `fresh explicit value uses own launch without mutating token`() {
        val next = "f".repeat(32)
        assertEquals(next, gate(value = next).take())
    }
}
