package dev.tvlink.receiver
import org.junit.Assert.*
import org.junit.Test
class PairEntryPolicyTest {
    private val token="a".repeat(32)
    @Test fun normalDebugSessionAdvertises() { assertFalse(PairEntryPolicy.localReplay(true,false,true,false,token)) }
    @Test fun replayRequiresEveryExplicitQualification() {
        assertTrue(PairEntryPolicy.localReplay(true,true,true,false,token))
        assertFalse(PairEntryPolicy.localReplay(false,true,true,false,token))
        assertFalse(PairEntryPolicy.localReplay(true,true,true,true,token))
        assertFalse(PairEntryPolicy.localReplay(true,true,true,false,"bad"))
    }
}
