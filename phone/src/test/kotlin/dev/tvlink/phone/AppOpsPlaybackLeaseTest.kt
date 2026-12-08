package dev.tvlink.phone

import org.junit.Assert.*
import org.junit.Test

class AppOpsPlaybackLeaseTest {
    private val allowed = AppOpsPlaybackLease.Admission(true,true,true,true,true,true,true,true,
        true,true,true,"dev.tvlink.testsource",10001,false)
    private class Fake : AppOpsPlaybackLease.Port {
        var snapshot = AppOpsPlaybackLease.Snapshot(10001,0,null,true)
        var saved: AppOpsPlaybackLease.Journal? = null
        var saveOk = true; var current = true; var clearOk = true
        var throwAfterWrite = false; var discardWrite = false
        var onSave: (() -> Unit)? = null
        val writes = mutableListOf<Int>()
        override fun save(journal: AppOpsPlaybackLease.Journal): Boolean {
            if (saveOk) saved = journal
            onSave?.invoke()
            return saveOk
        }
        override fun read() = snapshot
        override fun write(rawMode: Int) {
            check(saved != null)
            writes.add(rawMode)
            if (!discardWrite) snapshot = snapshot.copy(packageRaw=rawMode)
            if (throwAfterWrite) { throwAfterWrite=false; error("Unknown result") }
        }
        override fun current(ownerEpoch: Long, incarnation: Long) = current
        override fun clear(): Boolean { if(clearOk) saved=null; return clearOk }
    }
    private fun lease(f: Fake) = AppOpsPlaybackLease.Lease.prepare(allowed,f.snapshot,1,2,0,f)!!
    @Test fun rawModesAreNotEffectiveMode() {
        assertEquals(AppOpsPlaybackLease.Mode.ABSENT,AppOpsPlaybackLease.mode(null))
        assertEquals(AppOpsPlaybackLease.Mode.DEFAULT,AppOpsPlaybackLease.mode(3))
        assertEquals(AppOpsPlaybackLease.Mode.ALLOWED,AppOpsPlaybackLease.mode(0))
        assertEquals(AppOpsPlaybackLease.Mode.UNKNOWN,AppOpsPlaybackLease.mode(99))
    }
    @Test fun missingEntryCannotBePreciselyRestored() { assertFalse(AppOpsPlaybackLease.prepareAllowed(allowed,Fake().snapshot.copy(packageRaw=null))) }
    @Test fun explicitDefaultIsPrepared() { assertTrue(AppOpsPlaybackLease.prepareAllowed(allowed,Fake().snapshot.copy(packageRaw=3))) }
    @Test fun allowedIsPrepared() { assertTrue(AppOpsPlaybackLease.prepareAllowed(allowed,Fake().snapshot)) }
    @Test fun uidOverridesRejectedIncludingAllow() { for(m in listOf(0,1,2,4,99)) assertFalse(AppOpsPlaybackLease.prepareAllowed(allowed,Fake().snapshot.copy(uidRaw=m))) }
    @Test fun explicitUidDefaultAccepted() { assertTrue(AppOpsPlaybackLease.prepareAllowed(allowed,Fake().snapshot.copy(uidRaw=3))) }
    @Test fun preexistingDenyForegroundUnknownRejected() { for(m in listOf(1,2,4,99)) assertFalse(AppOpsPlaybackLease.prepareAllowed(allowed,Fake().snapshot.copy(packageRaw=m))) }
    @Test fun sharedUidRejected() { assertFalse(AppOpsPlaybackLease.admit(allowed.copy(sharedUid=true))) }
    @Test fun thirdPartyPackageRejected() { assertFalse(AppOpsPlaybackLease.admit(allowed.copy(packageName="third.party"))) }
    @Test fun taskShorthandPackageIsNotAnAlias() { assertFalse(AppOpsPlaybackLease.admit(allowed.copy(packageName="dev.tvlink.source"))) }
    @Test fun debugOffRejected() { assertFalse(AppOpsPlaybackLease.admit(allowed.copy(debug=false))) }
    @Test fun noOptInRejected() { assertFalse(AppOpsPlaybackLease.admit(allowed.copy(optIn=false))) }
    @Test fun noClaimRejected() { assertFalse(AppOpsPlaybackLease.admit(allowed.copy(claim=false))) }
    @Test fun pairingAndAuthorizationRequired() {
        assertFalse(AppOpsPlaybackLease.admit(allowed.copy(paired=false)))
        assertFalse(AppOpsPlaybackLease.admit(allowed.copy(authorized=false)))
    }
    @Test fun sourceAndFixtureRequired() {
        assertFalse(AppOpsPlaybackLease.admit(allowed.copy(source=false)))
        assertFalse(AppOpsPlaybackLease.admit(allowed.copy(fixture=false)))
    }
    @Test fun signatureTaskCaptureCurrentRequired() {
        for(a in listOf(allowed.copy(signature=false),allowed.copy(independentTask=false),
            allowed.copy(captureEligible=false),allowed.copy(current=false))) assertFalse(AppOpsPlaybackLease.admit(a))
    }
    @Test fun incompleteReadAndUidMismatchRejected() {
        assertFalse(AppOpsPlaybackLease.prepareAllowed(allowed,Fake().snapshot.copy(complete=false)))
        assertFalse(AppOpsPlaybackLease.prepareAllowed(allowed,Fake().snapshot.copy(uid=10002)))
    }
    @Test fun journalFailureNeverWrites() {
        val f=Fake();f.saveOk=false;assertEquals(AppOpsPlaybackLease.State.FAILED,lease(f).apply(0));assertTrue(f.writes.isEmpty())
    }
    @Test fun writeUnknownResultIsRecoveredNeverReplayed() {
        val f=Fake();f.throwAfterWrite=true;val l=lease(f)
        assertEquals(AppOpsPlaybackLease.State.RESTORED,l.apply(0));l.apply(1)
        assertEquals(listOf(1,0),f.writes);assertNull(f.saved)
    }
    @Test fun applyReadbackMismatchIsNotApplied() {
        val f=Fake();f.discardWrite=true;val l=lease(f)
        assertEquals(AppOpsPlaybackLease.State.RESTORED,l.apply(0));assertEquals("APPLY_READBACK_MISMATCH",l.failure)
    }
    @Test fun normalRestoreExactAllowed() {
        val f=Fake();val l=lease(f);assertEquals(AppOpsPlaybackLease.State.APPLIED,l.apply(0))
        assertEquals(AppOpsPlaybackLease.State.RESTORED,l.restore(AppOpsPlaybackLease.End.NORMAL));assertEquals(listOf(1,0),f.writes)
    }
    @Test fun normalRestoreExactDefaultNotAllow() {
        val f=Fake();f.snapshot=f.snapshot.copy(packageRaw=3);val l=lease(f);l.apply(0);l.restore(AppOpsPlaybackLease.End.NORMAL)
        assertEquals(listOf(1,3),f.writes)
    }
    @Test fun externalModeConflictNeverOverwritten() {
        val f=Fake();val l=lease(f);l.apply(0);f.snapshot=f.snapshot.copy(packageRaw=2)
        assertEquals(AppOpsPlaybackLease.State.FAILED,l.restore(AppOpsPlaybackLease.End.CANCEL));assertEquals(listOf(1),f.writes);assertNotNull(f.saved)
    }
    @Test fun reinstalledUidNeverWritten() {
        val f=Fake();val l=lease(f);l.apply(0);f.snapshot=f.snapshot.copy(uid=10002)
        assertEquals(AppOpsPlaybackLease.State.FAILED,l.restore(AppOpsPlaybackLease.End.RESTART));assertEquals(listOf(1),f.writes)
    }
    @Test fun staleIncarnationNeverApplies() {
        val f=Fake();val l=lease(f);f.current=false;assertEquals(AppOpsPlaybackLease.State.FAILED,l.apply(0));assertTrue(f.writes.isEmpty())
    }
    @Test fun changedBeforeWriteNeverApplies() {
        val f=Fake();val l=lease(f);f.snapshot=f.snapshot.copy(packageRaw=2)
        assertEquals(AppOpsPlaybackLease.State.FAILED,l.apply(0));assertTrue(f.writes.isEmpty())
    }
    @Test fun expiredPreparedLeaseNeverWrites() {
        val f=Fake();assertEquals(AppOpsPlaybackLease.State.FAILED,lease(f).apply(8000));assertTrue(f.writes.isEmpty())
    }
    @Test fun timerIsEightSecondsAndIdempotent() {
        val f=Fake();val l=lease(f);l.apply(0);assertEquals(AppOpsPlaybackLease.State.APPLIED,l.tick(7999))
        assertEquals(AppOpsPlaybackLease.State.RESTORED,l.tick(8000));l.tick(9000);assertEquals(listOf(1,0),f.writes)
    }
    @Test fun cancelCloseDeathWallStopExceptionsAreIdempotent() {
        for(end in AppOpsPlaybackLease.End.entries) {
            val f=Fake();val l=lease(f);l.apply(0);l.restore(end);l.restore(end);l.apply(1)
            assertEquals(listOf(1,0),f.writes);assertEquals(AppOpsPlaybackLease.State.RESTORED,l.state)
        }
    }
    @Test fun cancelledPreparedLeaseDoesNotClearOrWrite() {
        val f=Fake();val l=lease(f);l.restore(AppOpsPlaybackLease.End.CANCEL);l.apply(1);assertTrue(f.writes.isEmpty())
    }
    @Test fun restoreReadbackFailureRetainsJournal() {
        val f=Fake();val l=lease(f);l.apply(0);f.discardWrite=true
        assertEquals(AppOpsPlaybackLease.State.FAILED,l.restore(AppOpsPlaybackLease.End.NORMAL));assertNotNull(f.saved)
    }
    @Test fun clearFailureDoesNotClaimRestored() {
        val f=Fake();val l=lease(f);l.apply(0);f.clearOk=false
        assertEquals(AppOpsPlaybackLease.State.FAILED,l.restore(AppOpsPlaybackLease.End.NORMAL));assertNotNull(f.saved)
    }
    @Test fun productionWriteGateAlwaysBlocked() { assertFalse(AppOpsPlaybackLease.WRITE_ENABLED) }
    @Test fun externalIgnoredDuringJournalSaveIsNotOwned() {
        val f=Fake();val l=lease(f);f.onSave={ f.snapshot=f.snapshot.copy(packageRaw=1) }
        assertEquals(AppOpsPlaybackLease.State.RESTORED,l.apply(0));assertTrue(f.writes.isEmpty())
        assertEquals(1,f.snapshot.packageRaw)
    }
    @Test fun incarnationChangesDuringJournalSaveNeverWrites() {
        val f=Fake();val l=lease(f);f.onSave={ f.current=false }
        assertEquals(AppOpsPlaybackLease.State.RESTORED,l.apply(0));assertTrue(f.writes.isEmpty())
    }
    @Test fun uidOverrideDuringLeaseCannotBeOverwritten() {
        val f=Fake();val l=lease(f);l.apply(0);f.snapshot=f.snapshot.copy(uidRaw=1)
        assertEquals(AppOpsPlaybackLease.State.FAILED,l.restore(AppOpsPlaybackLease.End.OWNER_DEATH));assertEquals(listOf(1),f.writes)
    }
    @Test fun missingPackageDuringRestoreNeverWritesDefault() {
        val f=Fake();val l=lease(f);l.apply(0);f.snapshot=f.snapshot.copy(packageRaw=null)
        assertEquals(AppOpsPlaybackLease.State.FAILED,l.restore(AppOpsPlaybackLease.End.RESTART));assertEquals(listOf(1),f.writes)
    }
    @Test fun invalidEpochIncarnationAndDeadlineOverflowDenied() {
        val f=Fake()
        assertNull(AppOpsPlaybackLease.Lease.prepare(allowed,f.snapshot,0,2,0,f))
        assertNull(AppOpsPlaybackLease.Lease.prepare(allowed,f.snapshot,1,0,0,f))
        assertNull(AppOpsPlaybackLease.Lease.prepare(allowed,f.snapshot,1,2,Long.MAX_VALUE,f))
    }
    @Test fun repeatedApplyOnlyMutatesOnce() {
        val f=Fake();val l=lease(f);l.apply(0);l.apply(1);assertEquals(listOf(1),f.writes)
    }
}
