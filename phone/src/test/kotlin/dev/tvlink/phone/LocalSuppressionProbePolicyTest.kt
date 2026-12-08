package dev.tvlink.phone

import org.junit.Assert.*
import org.junit.Test

class LocalSuppressionProbePolicyTest {
    private val allowed = LocalSuppressionProbePolicy.Admission(true,true,true,true,true,true,true,true)
    private fun player(uid: Int = 10001, id: Int = 7, active: Boolean = true,
        usage: Int = 1, policy: Int = 1, proxy: Boolean = true) =
        LocalSuppressionProbePolicy.eligible(10001,uid,id,active,usage,policy,proxy)

    @Test fun explicitDebugLegalPcmObservationAdmitted() { assertTrue(LocalSuppressionProbePolicy.admit(allowed)) }
    @Test fun releaseDenied() { assertFalse(LocalSuppressionProbePolicy.admit(allowed.copy(debug=false))) }
    @Test fun noOptInDenied() { assertFalse(LocalSuppressionProbePolicy.admit(allowed.copy(optIn=false))) }
    @Test fun noClaimDenied() { assertFalse(LocalSuppressionProbePolicy.admit(allowed.copy(claimed=false))) }
    @Test fun noPairOrAuthorizationDenied() {
        assertFalse(LocalSuppressionProbePolicy.admit(allowed.copy(paired=false)))
        assertFalse(LocalSuppressionProbePolicy.admit(allowed.copy(authorized=false)))
    }
    @Test fun audioOffAndNonDefaultTransportDenied() {
        assertFalse(LocalSuppressionProbePolicy.admit(allowed.copy(audioOn=false)))
        assertFalse(LocalSuppressionProbePolicy.admit(allowed.copy(defaultPcm=false)))
    }
    @Test fun oldGenerationCancelAndRestartMustRequalify() {
        assertFalse(LocalSuppressionProbePolicy.admit(allowed.copy(current=false)))
        assertTrue(LocalSuppressionProbePolicy.admit(allowed))
    }
    @Test fun onlyExactUidAndNonAnonymousIdSelected() {
        assertFalse(player(uid=10002));assertFalse(player(uid=-1));assertFalse(player(id=-1));assertFalse(player(id=0))
        assertFalse(LocalSuppressionProbePolicy.eligible(2000,2000,7,true,1,1,true))
    }
    @Test fun onlyActiveMediaGameUnknownSelected() {
        for (usage in listOf(0,1,14)) assertTrue(player(usage=usage))
        for (usage in listOf(2,3,4,6,11,16)) assertFalse(player(usage=usage))
        assertFalse(player(active=false))
    }
    @Test fun captureRestrictionNeverBypassed() {
        for (policy in listOf(0,2,3,-1)) assertFalse(player(policy=policy))
    }
    @Test fun missingProxyUnsupported() { assertFalse(player(proxy=false)) }
    @Test fun observationNeverPermitsMutationOrGuessedIdRestore() {
        assertTrue(player());assertFalse(LocalSuppressionProbePolicy.suppressionSupported())
    }
}
