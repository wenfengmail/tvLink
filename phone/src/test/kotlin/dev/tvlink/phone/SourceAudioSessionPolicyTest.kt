package dev.tvlink.phone

import org.junit.Assert.*
import org.junit.Test

class SourceAudioSessionPolicyTest {
    @Test fun defaultOff() { assertFalse(SourceAudioSessionPolicy.flags(false,false)) }
    @Test fun conflictingFlagsDenied() { assertFalse(SourceAudioSessionPolicy.flags(true,true)) }
    @Test fun shortFlagRetained() { assertTrue(SourceAudioSessionPolicy.flags(true,false)) }
    @Test fun sessionFlagSeparate() { assertTrue(SourceAudioSessionPolicy.flags(false,true)) }
    @Test fun validRenewContinuesPastEightSeconds() {
        val p=SourceAudioSessionPolicy(0)
        for(i in 1L..20L) assertTrue(p.commit(i*2000,i,true) { true })
        assertEquals(48000,p.deadline);assertFalse(p.expired(40000))
    }
    @Test fun noRenewExpiresAtEight() { assertTrue(SourceAudioSessionPolicy(0).expired(8000)) }
    @Test fun tooFrequentRejected() { assertFalse(SourceAudioSessionPolicy(0).commit(1999,1,true) { true }) }
    @Test fun expiredCannotResurrect() { assertFalse(SourceAudioSessionPolicy(0).commit(8000,1,true) { true }) }
    @Test fun reorderedSequenceRejected() { assertFalse(SourceAudioSessionPolicy(0).commit(2000,2,true) { true }) }
    @Test fun duplicateDoesNotExtend() {
        val p=SourceAudioSessionPolicy(0);assertTrue(p.commit(2000,1,true) { true })
        assertFalse(p.commit(4000,1,true) { true });assertEquals(10000,p.deadline)
    }
    @Test fun invalidIdentityOrSourceDoesNotPersist() {
        var calls=0
        assertFalse(SourceAudioSessionPolicy(0).commit(2000,1,false) { calls++;true });assertEquals(0,calls)
    }
    @Test fun persistFailureClosesAndDoesNotExtend() {
        val p=SourceAudioSessionPolicy(0);assertFalse(p.commit(2000,1,true) { false })
        assertEquals(8000,p.deadline);assertTrue(p.expired(2000));assertFalse(p.commit(4000,1,true) { true })
    }
    @Test fun hardSixtySecondLimit() {
        val p=SourceAudioSessionPolicy(0)
        for(i in 1L..29L) assertTrue(p.commit(i*2000,i,true) { true })
        assertEquals(60000,p.deadline);assertFalse(p.commit(60000,30,true) { true });assertTrue(p.expired(60000))
    }
    @Test fun closeCancelsLateRenew() {
        val p=SourceAudioSessionPolicy(0);p.close();p.close()
        assertFalse(p.commit(2000,1,true) { true })
    }
    @Test fun originalRuntimeAdmissionRejectsThirdParty() {
        assertFalse(SourceAppOpsRuntimeLease.optIn(true,true,false,true,true,true,true,true,true))
    }
    @Test fun authorizationRequired() {
        assertFalse(SourceAppOpsRuntimeLease.optIn(true,true,true,true,true,true,false,true,true))
    }
    @Test fun delayedPersistenceDoesNotReviveExpiredGuard() {
        val p=SourceAudioSessionPolicy(0)
        assertFalse(p.commit(2000,1,true,{8000}) {true});assertEquals(8000,p.deadline)
    }
    @Test fun remoteExceptionStopsRenewal() {
        val p=SourceAudioSessionPolicy(0)
        assertFalse(p.commit(2000,1,true) { error("remote unknown") });assertTrue(p.expired(2000))
    }
    @Test fun closeDuringPersistenceCancelsLateResult() {
        val p=SourceAudioSessionPolicy(0)
        assertFalse(p.commit(2000,1,true) {p.close();true});assertEquals(8000,p.deadline)
    }
    @Test fun oneGuardFailureCannotExtendOtherIndefinitely() {
        val phone=SourceAudioSessionPolicy(0);val shell=SourceAudioSessionPolicy(0)
        assertFalse(shell.commit(2000,1,true) {next ->
            assertTrue(phone.commit(2000,1,true) {it==next});false
        })
        assertTrue(shell.expired(2000));assertTrue(phone.expired(10000))
    }
    @Test fun bothGuardsAcceptSameSequenceAndDeadline() {
        val phone=SourceAudioSessionPolicy(0);val shell=SourceAudioSessionPolicy(0)
        for(i in 1L..20L) {
            assertTrue(shell.commit(i*2000,i,true) {next -> phone.commit(i*2000,i,true) {it==next}})
            assertEquals(phone.sequence,shell.sequence);assertEquals(phone.deadline,shell.deadline)
        }
    }
    @Test fun oldPolicyCallbackCannotCloseReplacement() {
        val old=SourceAudioSessionPolicy(0);val replacement=SourceAudioSessionPolicy(10000)
        old.close();assertFalse(old.commit(2000,1,true) {true})
        assertFalse(replacement.expired(10000));assertEquals(18000,replacement.deadline)
    }
    @Test fun releaseBuildNoAdmission() {
        assertFalse(SourceAppOpsRuntimeLease.optIn(false,true,true,true,true,true,true,true,true))
    }
    @Test fun noPcmNoAdmission() {
        assertFalse(SourceAppOpsRuntimeLease.optIn(true,true,true,true,true,true,true,true,false))
    }
}
