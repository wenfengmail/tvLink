package dev.tvlink.phone

import org.junit.Assert.*
import org.junit.Test

class AudioClassificationTest {
    private val yes = AudioClassification.Tri.TRUE
    private val no = AudioClassification.Tri.FALSE
    private val unknown = AudioClassification.Tri.UNKNOWN
    private val good = AudioClassification.Player(yes, yes, yes, 1, yes)
    private fun render(vararg players: AudioClassification.Player, partial: Boolean = false): String {
        val s = AudioClassification.Summary();players.forEach { s.add(it) };return s.render(partial, false)
    }
    @Test fun allEligibleStillNeverPermitsSuppression() {
        assertTrue(render(good).contains("eligible=1"))
        assertFalse(LocalSuppressionProbePolicy.suppressionSupported())
    }
    @Test fun everyRefusalIndependentlyCounted() {
        val cases = listOf("idPositive" to good.copy(positiveId=no), "active" to good.copy(active=no),
            "usageAllowed" to good.copy(usageAllowed=no), "policyAllowed" to good.copy(capturePolicy=2),
            "proxyAvailable" to good.copy(proxy=no))
        for((name,p) in cases) {
            val r=render(p);assertTrue(r.contains("$name.false=1"));assertTrue(r.contains("eligible=0"))
            assertTrue(r.contains("observation_complete=1"))
        }
    }
    @Test fun multipleRefusalsNotShortCircuited() {
        val r=render(AudioClassification.Player(no,no,no,3,no))
        for(name in listOf("idPositive","active","usageAllowed","policyAllowed","proxyAvailable")) assertTrue(r.contains("$name.false=1"))
    }
    @Test fun unknownNeverFalse() {
        val r=render(AudioClassification.Player(unknown,unknown,unknown,null,unknown))
        for(name in listOf("idPositive","active","usageAllowed","policyAllowed","proxyAvailable")) {
            assertTrue(r.contains("$name.unknown=1"));assertTrue(r.contains("$name.false=0"))
        }
        assertTrue(r.contains("observation_complete=0"));assertEquals(unknown,AudioClassification.tri(null))
    }
    @Test fun safePolicyEnumeration() {
        val r=render(good,good.copy(capturePolicy=2),good.copy(capturePolicy=3),good.copy(capturePolicy=null))
        for(name in listOf("policy1","policy2","policy3","policyUnknown")) assertTrue(r.contains("$name=1"))
        assertTrue(r.contains("eligible=1"))
    }
    @Test fun noTargetsIsCompleteEmptyNotInventedReason() {
        val r=render();assertTrue(r.contains("targetPlayers=0 eligible=0"));assertTrue(r.contains("observation_complete=1"))
    }
    @Test fun unrecognizedPolicyIsUnknownNotRefusal() {
        for(policy in listOf(-1,0,4)) {
            val r=render(good.copy(capturePolicy=policy))
            assertTrue(r.contains("policyAllowed.unknown=1"));assertTrue(r.contains("policyAllowed.false=0"))
            assertTrue(r.contains("policyUnknown=1"));assertTrue(r.contains("observation_complete=0"))
        }
    }
    @Test fun truncationExplicitlyPartial() {
        val r=render(good,partial=true);assertTrue(r.contains("partial=1"));assertTrue(r.contains("observation_complete=0"))
    }
    @Test fun missingUidMakesCompletenessUnknownWithoutExportingIdentity() {
        val s=AudioClassification.Summary();s.complete=false
        val r=s.render(false,null);assertTrue(r.contains("observation_complete=0"))
        for(forbidden in listOf("uid=","pid=","playerId=","sessionId=","package=","media=")) assertFalse(r.contains(forbidden))
        assertTrue(r.contains("returnsActualId=unknown"))
    }
    @Test fun defaultOffNoAudioOldOwnerAndNotEnoughSentNeverClaim() {
        val g=AudioClassificationOnce()
        assertFalse(g.claim(100,false,true));assertFalse(g.claim(100,true,false));assertFalse(g.claim(99,true,true))
        assertTrue(g.claim(100,true,true))
    }
    @Test fun cancelBeforeThresholdPreventsRevival() {
        val g=AudioClassificationOnce();g.cancel();assertFalse(g.claim(100,true,true));assertFalse(g.claim(1000,true,true))
    }
    @Test fun thresholdOnceEvenAfterCounterResetAndDiagnosticFailure() {
        val g=AudioClassificationOnce();assertTrue(g.claim(100,true,true))
        runCatching { error("diagnostic failed") }
        for(sent in listOf(0L,99L,100L,200L,1000L)) assertFalse(g.claim(sent,true,true))
    }
    @Test fun cancellationAfterClaimNeverReopensGate() {
        val g=AudioClassificationOnce();assertTrue(g.claim(101,true,true));g.cancel();assertFalse(g.claim(200,true,true))
    }
    @Test fun concurrentClaimsHaveExactlyOneWinner() {
        val g=AudioClassificationOnce()
        val winners=java.util.concurrent.atomic.AtomicInteger()
        val start=java.util.concurrent.CountDownLatch(1)
        val threads=(1..8).map { Thread { start.await();if(g.claim(100,true,true)) winners.incrementAndGet() } }
        threads.forEach { it.start() };start.countDown()
        threads.forEach { it.join(2000);assertFalse(it.isAlive) }
        assertEquals(1,winners.get())
    }
}
