package dev.tvlink.phone

import org.junit.Assert.*
import org.junit.Test

class SourceAppOpsReconnectOncePolicyTest {
    private fun started() = SourceAppOpsReconnectOncePolicy().also { assertTrue(it.begin(2, 100, true, true)) }
    @Test fun authorizedJournalAllowsOneAttempt() { assertTrue(started().accepts(2, 100, true)) }
    @Test fun noJournalNoAttempt() { assertFalse(SourceAppOpsReconnectOncePolicy().begin(2,100,true,false)) }
    @Test fun invalidJournalNoAttempt() { assertFalse(SourceAppOpsReconnectOncePolicy().begin(2,100,true,false)) }
    @Test fun deniedNoAttempt() { assertFalse(SourceAppOpsReconnectOncePolicy().begin(2,100,false,true)) }
    @Test fun serverDeadNoAttempt() { assertFalse(SourceAppOpsReconnectOncePolicy().begin(2,100,false,true)) }
    @Test fun revokedDuringBindCannotAccept() { assertFalse(started().accepts(2,101,false)) }
    @Test fun duplicateDeathNoRetry() { assertFalse(started().begin(3,101,true,true)) }
    @Test fun oldGenerationCannotTakeOver() { assertFalse(started().complete(1,101,true,true)) }
    @Test fun oldGenerationDoesNotConsumeCurrent() { val p=started(); assertFalse(p.complete(1,101,true,true)); assertTrue(p.complete(2,102,true,true)) }
    @Test fun closeCancelsResult() { val p=started();p.cancel();assertFalse(p.complete(2,101,true,true)) }
    @Test fun closeCannotRebind() { val p=started();p.cancel();assertFalse(p.begin(3,102,true,true)) }
    @Test fun deadlineExactRejected() { assertFalse(started().accepts(2,8100,true)) }
    @Test fun beforeDeadlineAccepted() { assertTrue(started().accepts(2,8099,true)) }
    @Test fun failedRecoveryCannotEnableRequests() { val p=started();assertFalse(p.complete(2,101,true,false));assertFalse(p.pending) }
    @Test fun failedBindCannotLoop() { val p=started();p.cancel();assertFalse(p.begin(3,102,true,true)) }
    @Test fun recoveryBeforeReady() { val p=started();assertTrue(p.pending);assertTrue(p.complete(2,101,true,true));assertFalse(p.pending) }
    @Test fun duplicateSuccessRejected() { val p=started();assertTrue(p.complete(2,101,true,true));assertFalse(p.complete(2,102,true,true)) }
    @Test fun revokedResultNotReady() { assertFalse(started().complete(2,101,false,true)) }
    @Test fun timeoutResultNotReady() { assertFalse(started().complete(2,8101,true,true)) }
    @Test fun noJournalPreservesOrdinaryLifecycle() { val p=SourceAppOpsReconnectOncePolicy();assertFalse(p.begin(2,100,true,false));assertFalse(p.wasAttempted()) }
    @Test fun successfulRecoveryStillCannotAutoRetry() { val p=started();assertTrue(p.complete(2,101,true,true));assertTrue(p.wasAttempted());assertFalse(p.begin(3,102,true,true)) }
    @Test fun uidThenRecoveryBeforeReadyNoLaunch() { val events=mutableListOf<String>();val p=started();assertTrue(p.recoverBeforeReady(2,{101},{true},{events.add("uid");2000},{events.add("recover");true}));assertEquals(listOf("uid","recover"),events);assertTrue(p.pending) }
    @Test fun nonShellCannotRecover() { val p=started();assertFalse(p.recoverBeforeReady(2,{101},{true},{10000},{fail("must not recover");true})) }
    @Test fun failedReadbackCannotBeReady() { val p=started();assertFalse(p.recoverBeforeReady(2,{101},{true},{2000},{false})) }
    @Test fun cancellationDuringUidSkipsRecovery() { val p=started();assertFalse(p.recoverBeforeReady(2,{101},{true},{p.cancel();2000},{fail("must not recover");true})) }
    @Test fun cancellationDuringBinderDiscardsResult() { val p=started();assertFalse(p.recoverBeforeReady(2,{101},{true},{2000},{p.cancel();true})) }
}
