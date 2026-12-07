package dev.tvlink.protocol
import org.junit.Assert.*
import org.junit.Test
class AudioThreadPriorityTest {
    @Test fun flagsAndToken() {
        val token = "a".repeat(32)
        assertTrue(AudioThreadPriority.enabled(true, token, true))
        assertFalse(AudioThreadPriority.enabled(false, token, true))
        assertFalse(AudioThreadPriority.enabled(true, token, false))
        assertFalse(AudioThreadPriority.enabled(true, null, true))
        assertFalse(AudioThreadPriority.enabled(true, "invalid", true))
    }
    @Test fun disabledCallsNothing() {
        assertNull(AudioThreadPriority.apply(false, { error("tid") }, { error("set") }, { error("get") }))
    }
    @Test fun actualTidPriority() {
        var requested = 0
        val result = AudioThreadPriority.apply(true, { 42 }, { requested = it }, { assertEquals(42,it); -16 })!!
        assertEquals(-16,requested); assertEquals(42,result.tid); assertEquals(-16,result.actual); assertTrue(result.applied)
    }
    @Test fun deniedStillReadsActual() {
        val result = AudioThreadPriority.apply(true, { 42 }, { throw SecurityException() }, { 0 })!!
        assertFalse(result.applied); assertEquals(0,result.actual)
    }
    @Test fun getterFailureUnavailable() {
        val result = AudioThreadPriority.apply(true, { 42 }, {}, { throw IllegalArgumentException() })!!
        assertFalse(result.applied); assertEquals(AudioThreadPriority.UNAVAILABLE,result.actual)
    }
    @Test fun mismatchIsNotSuccess() {
        assertFalse(AudioThreadPriority.apply(true, { 42 }, {}, { -10 })!!.applied)
    }
}
