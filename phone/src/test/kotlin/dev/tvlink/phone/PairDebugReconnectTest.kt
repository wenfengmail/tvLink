package dev.tvlink.phone
import org.junit.Assert.*
import org.junit.Test
class PairDebugReconnectTest {
    @Test fun completedRecordingLeavesOldTokenBurnedAndNewNormalEntryUnrecorded() {
        val old=PairDebugOptIn(true,true,"a".repeat(32),false)
        assertEquals("a".repeat(32),old.take());old.invalidate()
        assertThrows(IllegalStateException::class.java) { old.take() }
        val normal=PairDebugOptIn(true,false,null,false)
        assertNull(normal.take());assertNull(normal.take())
        assertNull(PairDebugOptIn(true,false,null,true).take())
    }
}
