package dev.tvlink.phone

import org.junit.Assert.*
import org.junit.Test

/** Real runtime state machine with controlled API/journal ports; not an audibility claim. */
class SourceAppOpsRuntimeLeaseTest {
    private class Port : SourceAppOpsRuntimeLease.Port {
        var snapshot=SourceAppOpsRuntimeLease.Snapshot(10001,"signature",null,null,0)
        var saved: SourceAppOpsRuntimeLease.Record?=null
        var saveOk=true;var clearOk=true;var live=true;var clock=0L
        var unknownWrite=false;var readFails=false
        var onSave: (() -> Unit)?=null
        val writes=mutableListOf<Int>()
        override fun read(): SourceAppOpsRuntimeLease.Snapshot { if(readFails) error("permission");return snapshot }
        override fun save(record: SourceAppOpsRuntimeLease.Record): Boolean { if(saveOk) saved=record;onSave?.invoke();return saveOk }
        override fun clear(): Boolean { if(clearOk) saved=null;return clearOk }
        override fun write(mode: Int) {
            check(saved!=null);writes.add(mode);snapshot=snapshot.copy(packageMode=mode)
            if(unknownWrite) { unknownWrite=false;error("result unknown") }
        }
        override fun current()=live
        override fun now()=clock
    }
    private fun lease(p: Port)=SourceAppOpsRuntimeLease.Lease(SourceAppOpsRuntimeLease.Record(p.snapshot.uid,
        p.snapshot.signature,p.snapshot.packageMode,p.snapshot.defaultMode,1,2,1,8000),p)
    @Test fun normalNullIsAbsentAndAdmitted() { assertTrue(SourceAppOpsRuntimeLease.originalAllowed(Port().snapshot)) }
    @Test fun defaultZeroNotModeDefaultThree() { assertTrue(SourceAppOpsRuntimeLease.safe(Port().snapshot));assertFalse(SourceAppOpsRuntimeLease.safe(Port().snapshot.copy(defaultMode=3))) }
    @Test fun apiFailureIsNotAbsent() { val p=Port();p.readFails=true;assertTrue(lease(p).apply().startsWith("BLOCKED"));assertTrue(p.writes.isEmpty()) }
    @Test fun absentRestoresActualDefaultZero() { val p=Port();val l=lease(p);l.apply();assertEquals("RESTORED_READBACK",l.restore());assertEquals(listOf(1,0),p.writes) }
    @Test fun defaultReadbackEntryAllowed() { val p=Port();val r=lease(p).record;assertTrue(SourceAppOpsRuntimeLease.restored(r,p.snapshot.copy(packageMode=0))) }
    @Test fun originalThreeRestoresThreeNotZero() { val p=Port();p.snapshot=p.snapshot.copy(packageMode=3);val l=lease(p);l.apply();l.restore();assertEquals(listOf(1,3),p.writes) }
    @Test fun explicitAllowRestoresAllow() { val p=Port();p.snapshot=p.snapshot.copy(packageMode=0);val l=lease(p);l.apply();l.restore();assertEquals(listOf(1,0),p.writes) }
    @Test fun uidDefaultZeroAllowed() { assertTrue(SourceAppOpsRuntimeLease.safe(Port().snapshot.copy(uidMode=0))) }
    @Test fun uidNondefaultRulesRefused() { for(m in listOf(1,2,3,4,99)) assertFalse(SourceAppOpsRuntimeLease.safe(Port().snapshot.copy(uidMode=m))) }
    @Test fun packageOriginalDenyRefused() { for(m in listOf(1,2,4,99)) assertFalse(SourceAppOpsRuntimeLease.originalAllowed(Port().snapshot.copy(packageMode=m))) }
    @Test fun journalFailureNeverWrites() { val p=Port();p.saveOk=false;assertEquals("BLOCKED_JOURNAL_FAILED",lease(p).apply());assertTrue(p.writes.isEmpty()) }
    @Test fun writeBeforeLogAndUnknownResultNotReplayed() { val p=Port();p.unknownWrite=true;val l=lease(p);assertEquals("RESTORED_READBACK",l.apply());l.apply();assertEquals(listOf(1,0),p.writes) }
    @Test fun exactEightSecondDeadline() { val p=Port();val l=lease(p);l.apply();p.clock=7999;assertEquals("APPLIED_CAPTURE_EFFECT_UNVERIFIED",l.tick());p.clock=8000;assertEquals("RESTORED_READBACK",l.tick()) }
    @Test fun expiredBeforeApplyNoWrite() { val p=Port();p.clock=8000;lease(p).apply();assertTrue(p.writes.isEmpty()) }
    @Test fun deadlineIncludesJournalTime() { val p=Port();p.onSave={p.clock=8000};assertEquals("RESTORED_READBACK",lease(p).apply());assertTrue(p.writes.isEmpty()) }
    @Test fun normalEndRestoresIdempotently() { val p=Port();val l=lease(p);l.apply();l.restore();l.restore();assertEquals(listOf(1,0),p.writes) }
    @Test fun ownerDeathBeforeWriteRefuses() { val p=Port();p.onSave={p.live=false};lease(p).apply();assertTrue(p.writes.isEmpty()) }
    @Test fun ownerDeathAfterApplyStillRestores() { val p=Port();val l=lease(p);l.apply();p.live=false;assertEquals("RESTORED_READBACK",l.restore()) }
    @Test fun audioCloseRestoresWithoutCurrentOwner() { val p=Port();val l=lease(p);l.apply();p.live=false;l.restore();assertNull(p.saved) }
    @Test fun externalDifferentModeNeverOverwritten() { val p=Port();val l=lease(p);l.apply();p.snapshot=p.snapshot.copy(packageMode=2);assertEquals("RECOVERY_PENDING_EXTERNAL_CONFLICT",l.restore());assertEquals(listOf(1),p.writes);assertNotNull(p.saved) }
    @Test fun uidReinstallNeverOverwritten() { val p=Port();val l=lease(p);l.apply();p.snapshot=p.snapshot.copy(uid=10002);assertTrue(l.restore().startsWith("RECOVERY_PENDING"));assertEquals(listOf(1),p.writes) }
    @Test fun signatureChangeNeverOverwritten() { val p=Port();val l=lease(p);l.apply();p.snapshot=p.snapshot.copy(signature="other");assertTrue(l.restore().startsWith("RECOVERY_PENDING"));assertEquals(listOf(1),p.writes) }
    @Test fun newUidRuleNeverOverwritten() { val p=Port();val l=lease(p);l.apply();p.snapshot=p.snapshot.copy(uidMode=2);assertTrue(l.restore().startsWith("RECOVERY_PENDING"));assertEquals(listOf(1),p.writes) }
    @Test fun restartRecoversBeforeAnotherOwner() { val p=Port();val l=lease(p);l.apply();assertEquals("RESTORED_READBACK",SourceAppOpsRuntimeLease.recover(p.saved!!,p));assertNull(p.saved) }
    @Test fun clearFailureRetainsJournal() { val p=Port();val l=lease(p);l.apply();p.clearOk=false;assertTrue(l.restore().startsWith("RECOVERY_PENDING"));assertNotNull(p.saved) }
    @Test fun restoreApiFailureRetainsJournal() { val p=Port();val l=lease(p);l.apply();p.readFails=true;assertEquals("RECOVERY_PENDING_API_UNKNOWN",l.restore());assertNotNull(p.saved) }
    @Test fun repeatedApplyOnlyOneIgnoredWrite() { val p=Port();val l=lease(p);l.apply();l.apply();assertEquals(listOf(1),p.writes) }
    @Test fun unknownSnapshotFailsClosed() { assertFalse(SourceAppOpsRuntimeLease.safe(Port().snapshot.copy(complete=false))) }
    @Test fun normalEntryDoesNotAdmit() { assertFalse(SourceAppOpsRuntimeLease.optIn(true,false,true,true,true,true,true,true,true)) }
    @Test fun releaseBuildDoesNotAdmit() { assertFalse(SourceAppOpsRuntimeLease.optIn(false,true,true,true,true,true,true,true,true)) }
    @Test fun thirdPartyDoesNotAdmit() { assertFalse(SourceAppOpsRuntimeLease.optIn(true,true,false,true,true,true,true,true,true)) }
    @Test fun fixtureDisabledDoesNotAdmit() { assertFalse(SourceAppOpsRuntimeLease.optIn(true,true,true,false,true,true,true,true,true)) }
    @Test fun audioDisabledDoesNotAdmit() { assertFalse(SourceAppOpsRuntimeLease.optIn(true,true,true,true,false,true,true,true,true)) }
    @Test fun unpairedDoesNotAdmit() { assertFalse(SourceAppOpsRuntimeLease.optIn(true,true,true,true,true,false,true,true,true)) }
    @Test fun unauthorizedDoesNotAdmit() { assertFalse(SourceAppOpsRuntimeLease.optIn(true,true,true,true,true,true,false,true,true)) }
    @Test fun staleDoesNotAdmit() { assertFalse(SourceAppOpsRuntimeLease.optIn(true,true,true,true,true,true,true,false,true)) }
    @Test fun aacOrUdpDoesNotAdmit() { assertFalse(SourceAppOpsRuntimeLease.optIn(true,true,true,true,true,true,true,true,false)) }
    @Test fun explicitSourceOptInAdmits() { assertTrue(SourceAppOpsRuntimeLease.optIn(true,true,true,true,true,true,true,true,true)) }
    @Test fun noNonzeroBaselineDoesNotAdmit() { assertFalse(SourceAppOpsRuntimeLease.baselineAllowed(100,0));assertFalse(SourceAppOpsRuntimeLease.baselineAllowed(99,99));assertTrue(SourceAppOpsRuntimeLease.baselineAllowed(100,1)) }
    @Test fun externalIgnoredBeforeOurWriteNotOverwritten() { val p=Port();val l=lease(p);p.onSave={p.snapshot=p.snapshot.copy(packageMode=1)};assertEquals("RECOVERY_PENDING_PREWRITE_EXTERNAL_CHANGED",l.apply());assertTrue(p.writes.isEmpty());assertNotNull(p.saved) }
    @Test fun identityChangedDuringJournalNeverWrites() { val p=Port();val l=lease(p);p.onSave={p.snapshot=p.snapshot.copy(signature="other")};l.apply();assertTrue(p.writes.isEmpty());assertNotNull(p.saved) }
}
