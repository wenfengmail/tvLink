package dev.tvlink.phone

import org.junit.Assert.*
import org.junit.Test

class SourceSessionCapturePolicyTest {
    private val uid=10001
    private fun p(state: Int?=2, policy: Int?=1, usage: Int?=1, id: Int=uid) =
        SourceSessionCapturePolicy.Player(id,state,policy,usage)
    private fun eligible(vararg players: SourceSessionCapturePolicy.Player) =
        SourceSessionCapturePolicy.evaluate(uid,players.toList()).eligible
    @Test fun startedLegalWithoutLocalAudibilityDependency() { assertTrue(eligible(p())) }
    @Test fun unknownUsageAllowed() { assertTrue(eligible(p(usage=0))) }
    @Test fun gameUsageAllowed() { assertTrue(eligible(p(usage=14))) }
    @Test fun systemOnlyCaptureDenied() { assertFalse(eligible(p(policy=2))) }
    @Test fun captureNoneDenied() { assertFalse(eligible(p(policy=3))) }
    @Test fun voiceDenied() { assertFalse(eligible(p(usage=2))) }
    @Test fun signallingDenied() { assertFalse(eligible(p(usage=3))) }
    @Test fun alarmDenied() { assertFalse(eligible(p(usage=4))) }
    @Test fun unknownPolicyDenied() { assertFalse(eligible(p(policy=0))) }
    @Test fun missingPolicyDenied() { assertFalse(eligible(p(policy=null))) }
    @Test fun missingUsageDenied() { assertFalse(eligible(p(usage=null))) }
    @Test fun missingStateDenied() { assertFalse(eligible(p(state=null))) }
    @Test fun unknownStateDenied() { assertFalse(eligible(p(state=-1))) }
    @Test fun futureStateDenied() { assertFalse(eligible(p(state=5))) }
    @Test fun releasedNotPlayback() { assertFalse(eligible(p(state=0))) }
    @Test fun idleNotPlayback() { assertFalse(eligible(p(state=1))) }
    @Test fun pausedNotPlayback() { assertFalse(eligible(p(state=3))) }
    @Test fun stoppedNotPlayback() { assertFalse(eligible(p(state=4))) }
    @Test fun emptyDenied() { assertFalse(eligible()) }
    @Test fun otherUidCannotAdmit() { assertFalse(eligible(p(id=10002))) }
    @Test fun anonymousUidFailsEvenAlongsideLegalTarget() { assertFalse(eligible(p(),p(id=-1))) }
    @Test fun unknownTargetAlongsideLegalDenied() { assertFalse(eligible(p(),p(state=99))) }
    @Test fun multipleLegalStartedAdmitted() { assertTrue(eligible(p(),p(usage=14))) }
    @Test fun mixedCaptureDenialBlocksAll() { assertFalse(eligible(p(),p(policy=3))) }
    @Test fun mixedVoiceBlocksAll() { assertFalse(eligible(p(),p(usage=2))) }
    @Test fun pausedDenialDoesNotRepresentActiveCapture() { assertTrue(eligible(p(),p(state=3,policy=3,usage=2))) }
    @Test fun unknownPausedAttributesFailClosed() { assertFalse(eligible(p(),p(state=3,policy=null))) }
    @Test fun otherKnownUidForbiddenPlayerNotExpanded() { assertTrue(eligible(p(),p(policy=3,usage=2,id=10002))) }
    @Test fun exactBoundAccepted() { assertTrue(SourceSessionCapturePolicy.evaluate(uid,List(256) { p() }).eligible) }
    @Test fun overBoundDenied() { assertFalse(SourceSessionCapturePolicy.evaluate(uid,List(257) { p() }).eligible) }
    @Test fun anonymousTargetDenied() { assertFalse(SourceSessionCapturePolicy.evaluate(-1,listOf(p())).eligible) }
    @Test fun numericCountsAndCompleteness() {
        val d=SourceSessionCapturePolicy.evaluate(uid,listOf(p(),p(policy=3),p(state=3)))
        assertFalse(d.eligible);assertTrue(d.complete);assertEquals(3,d.target)
        assertEquals(2,d.started);assertEquals(1,d.allowed);assertEquals(1,d.blocked)
    }
    @Test fun defaultAndShortEntryFlagsUnchanged() {
        assertFalse(SourceAudioSessionPolicy.flags(false,false))
        assertTrue(SourceAudioSessionPolicy.flags(true,false))
        assertFalse(SourceAudioSessionPolicy.flags(true,true))
        assertTrue(SourceAudioSessionPolicy(0).expired(8000))
    }
}
