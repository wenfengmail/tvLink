package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test

class AudioAnchorPolicyTest {
    private val budget=AudioPcm.MAX_AGE_NS
    @Test fun `zero signed drift and exact eighty ms boundaries pass`() {
        for(error in listOf(0L,-1L,1L,-budget,budget))
            assertEquals(AudioAnchorPolicy.Action.PASS,AudioAnchorPolicy.decide(error))
    }
    @Test fun `early catchup rebases without requesting a late reset`() {
        for(error in listOf(-budget-1,-335_000_000L,Long.MIN_VALUE))
            assertEquals(AudioAnchorPolicy.Action.REBASE_NEGATIVE,AudioAnchorPolicy.decide(error))
    }
    @Test fun `positive lateness still resets including maximum signed error`() {
        for(error in listOf(budget+1,335_000_000L,Long.MAX_VALUE))
            assertEquals(AudioAnchorPolicy.Action.RESET_LATE,AudioAnchorPolicy.decide(error))
    }
    @Test fun `late network arrival followed by early catchup resets once then rebases`() {
        var sourceAnchor=9_000_000_000L;var localAnchor=1_000_000_000L
        var resets=0;var rebases=0
        val source=listOf(9_010_000_000L,9_110_000_000L,9_120_000_000L)
        val local=listOf(1_345_000_000L,1_355_000_000L,1_365_000_000L)
        for(i in source.indices) {
            val error=AudioPcm.relativeError(source[i],sourceAnchor,local[i],localAnchor)
            val action=AudioAnchorPolicy.decide(error)
            when(action) {
                AudioAnchorPolicy.Action.RESET_LATE -> resets++
                AudioAnchorPolicy.Action.REBASE_NEGATIVE -> rebases++
                AudioAnchorPolicy.Action.PASS -> Unit
            }
            if(action!=AudioAnchorPolicy.Action.PASS) { sourceAnchor=source[i];localAnchor=local[i] }
        }
        assertEquals(1,resets);assertEquals(1,rebases)
        assertEquals(0L,AudioPcm.relativeError(source.last(),sourceAnchor,local.last(),localAnchor))
    }
    @Test fun `rebase never revives rejected duplicate old generation or disconnected chunk`() {
        val guard=AudioLifetime(7,3)
        assertTrue(guard.accept(7,3,1,true))
        assertFalse(guard.accept(7,3,1,true));assertFalse(guard.accept(7,2,2,true))
        assertFalse(guard.accept(7,3,2,false));assertTrue(guard.accept(7,3,2,true))
        assertEquals(AudioAnchorPolicy.Action.REBASE_NEGATIVE,AudioAnchorPolicy.decide(-budget-1))
        guard.close();assertFalse(guard.accept(7,3,3,true))
    }
}
