package dev.tvlink.phone

import org.junit.Assert.*
import org.junit.Test

/** Exercise renewal with the unchanged real apply/recovery policy, not a simulated device. */
class SourceAudioSessionRestorationTest {
    private class Port(original: Int?) : SourceAppOpsRuntimeLease.Port {
        var snapshot=SourceAppOpsRuntimeLease.Snapshot(10001,"signature",original,null,0)
        var saved: SourceAppOpsRuntimeLease.Record?=null
        val writes=mutableListOf<Int>()
        var clock=0L;var active=true;var clearOk=true
        override fun read()=snapshot
        override fun now()=clock
        override fun current()=active
        override fun save(record: SourceAppOpsRuntimeLease.Record): Boolean {saved=record;return true}
        override fun clear(): Boolean {if(clearOk)saved=null;return clearOk}
        override fun write(mode: Int) {check(saved!=null);writes.add(mode);snapshot=snapshot.copy(packageMode=mode)}
    }
    private fun exercise(original: Int?, end: (SourceAppOpsRuntimeLease.Lease,Port) -> Unit) {
        val p=Port(original)
        val r=SourceAppOpsRuntimeLease.Record(10001,"signature",original,0,1,2,3,8000)
        val lease=SourceAppOpsRuntimeLease.Lease(r,p);val renewal=SourceAudioSessionPolicy(0)
        assertEquals("APPLIED_CAPTURE_EFFECT_UNVERIFIED",lease.apply())
        for(i in 1L..15L) {
            p.clock=i*2000
            assertTrue(renewal.commit(p.clock,i,p.active) {true})
            lease.apply() // An accidental repeated request still cannot reapply AppOps.
            assertEquals(r,p.saved);assertEquals(listOf(1),p.writes)
        }
        assertEquals(8000,lease.record.deadline);assertEquals(38000,renewal.deadline)
        end(lease,p)
    }
    @Test fun absentOriginalRestoredAfterRenewal() {exercise(null) {l,p -> assertEquals("RESTORED_READBACK",l.restore());assertEquals(listOf(1,0),p.writes)}}
    @Test fun explicitZeroRestoredAfterRenewal() {exercise(0) {l,p -> l.restore();assertEquals(listOf(1,0),p.writes)}}
    @Test fun modeThreeNeverReplacedByAllow() {exercise(3) {l,p -> l.restore();assertEquals(listOf(1,3),p.writes)}}
    @Test fun externalConflictRetainsOriginalJournal() {exercise(3) {l,p -> p.snapshot=p.snapshot.copy(packageMode=2);assertEquals("RECOVERY_PENDING_EXTERNAL_CONFLICT",l.restore());assertEquals(3,p.saved!!.original);assertEquals(listOf(1),p.writes)}}
    @Test fun deadOwnerRestoresOriginalNotNewSnapshot() {exercise(3) {l,p -> p.active=false;l.restore();assertEquals(listOf(1,3),p.writes)}}
    @Test fun uidChangedRetainsJournalWithoutWrite() {exercise(0) {l,p -> p.snapshot=p.snapshot.copy(uid=10002);assertTrue(l.restore().startsWith("RECOVERY_PENDING"));assertNotNull(p.saved);assertEquals(listOf(1),p.writes)}}
    @Test fun signatureChangedRetainsJournal() {exercise(0) {l,p -> p.snapshot=p.snapshot.copy(signature="replacement");assertTrue(l.restore().startsWith("RECOVERY_PENDING"));assertNotNull(p.saved)}}
    @Test fun journalClearFailureDoesNotClaimSuccess() {exercise(3) {l,p -> p.clearOk=false;assertTrue(l.restore().startsWith("RECOVERY_PENDING"));assertNotNull(p.saved)}}
    @Test fun authorizedRestartUsesImmutableOriginalRecord() {exercise(3) {_,p -> assertEquals("RESTORED_READBACK",SourceAppOpsRuntimeLease.recover(p.saved!!,p));assertEquals(listOf(1,3),p.writes)}}
    @Test fun closeRestorationIsIdempotent() {exercise(3) {l,p -> l.restore();l.restore();assertEquals(listOf(1,3),p.writes)}}
}
