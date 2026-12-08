package dev.tvlink.phone

import org.junit.Assert.*
import org.junit.Test

class SourceAppOpsTriggerOnceTest {
    @Test fun zeroThrough99CannotClaim() {
        val gate=SourceAppOpsTriggerOnce()
        for(seq in 0L..99L) assertFalse(gate.claim(seq,100,true,true,true))
        assertTrue(gate.claim(100,1,true,true,true))
    }
    @Test fun silent100ThenFirstNonzero101Claims() {
        val gate=SourceAppOpsTriggerOnce()
        assertFalse(gate.claim(100,0,true,true,true))
        assertTrue(gate.claim(101,1,true,true,true))
        for(seq in 102L..3000L) assertFalse(gate.claim(seq,seq,true,true,true))
    }
    @Test fun manySilentBlocksDoNotBurnClaim() {
        val gate=SourceAppOpsTriggerOnce()
        for(seq in 100L..2900L) assertFalse(gate.claim(seq,0,true,true,true))
        assertTrue(gate.claim(2901,1,true,true,true))
    }
    @Test fun claimedFailureCannotRetry() {
        val gate=SourceAppOpsTriggerOnce()
        assertTrue(gate.claim(100,1,true,true,true))
        assertFalse(gate.claim(101,2,true,true,true))
    }
    @Test fun cancelBeforeAdmissionIsPermanent() {
        val gate=SourceAppOpsTriggerOnce();gate.cancel();gate.cancel()
        assertFalse(gate.claim(101,1,true,true,true))
    }
    @Test fun cancelAfterClaimNeverRearms() {
        val gate=SourceAppOpsTriggerOnce();assertTrue(gate.claim(100,1,true,true,true));gate.cancel()
        assertFalse(gate.claim(200,100,true,true,true))
    }
    @Test fun oldOwnerCannotClaim() {
        val gate=SourceAppOpsTriggerOnce()
        assertFalse(gate.claim(100,1,true,true,false))
        assertTrue(gate.claim(101,1,true,true,true))
    }
    @Test fun noOptInCannotClaim() {
        val gate=SourceAppOpsTriggerOnce()
        assertFalse(gate.claim(100,1,false,true,true))
        assertTrue(gate.claim(101,1,true,true,true))
    }
    @Test fun closedOwnerCannotClaim() {
        assertFalse(SourceAppOpsTriggerOnce().claim(100,1,true,false,true))
    }
    @Test fun negativeBaselineCannotClaim() {
        val gate=SourceAppOpsTriggerOnce()
        assertFalse(gate.claim(-1,1,true,true,true));assertFalse(gate.claim(100,-1,true,true,true))
        assertTrue(gate.claim(100,1,true,true,true))
    }
}
