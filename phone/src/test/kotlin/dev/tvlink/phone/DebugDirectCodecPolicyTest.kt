package dev.tvlink.phone

import org.junit.Assert.*
import org.junit.Test

class DebugDirectCodecPolicyTest {
    private val start = 123_000_000_000L
    private fun measured(): DirectMeasurement {
        val inputs = (0 until 600).map { slot ->
            val ns = DirectCadence.deadline(start,slot) + 100_000L
            DirectInput(slot,ns,ns+100_000L,DirectCadence.ptsUs(ns),true)
        }
        return DirectMeasurement(start,start+10_000_000_000L,1920,1080,true,true,0,false,inputs,
            inputs.map { DirectOutput(it.endNs+100_000L,it.ptsUs,0,100) })
    }
    @Test fun busyDoesNotConsumeRun() { val g=DirectRunGate();assertNull(g.begin(true));assertNotNull(g.begin(false)) }
    @Test fun repeatClickDeniedUntilCleanup() { val g=DirectRunGate();val id=g.begin(false)!!;assertNull(g.begin(false));g.cancel(id);assertNull(g.begin(false));assertTrue(g.finish(id));assertNotNull(g.begin(false)) }
    @Test fun cancelRevokesLateCallback() { val g=DirectRunGate();val id=g.begin(false)!!;g.cancel(id);assertFalse(g.accepts(id)) }
    @Test fun abortAndOldFinishCannotReviveDifferentRun() { val g=DirectRunGate();val a=g.begin(false)!!;g.cancel(a);g.finish(a);val b=g.begin(false)!!;assertFalse(g.accepts(a));assertFalse(g.finish(a));assertTrue(g.accepts(b)) }
    @Test fun nativeClockNsConvertedToUsOnce() { assertEquals(1234567L,DirectCadence.ptsUs(1234567890L));assertEquals(60,DirectCadence.slot(start,start+1_000_000_000L)) }
    @Test fun boundaryDoesNotProduce601stSlot() { assertEquals(599,DirectCadence.slot(start,start+9_999_999_999L));assertEquals(-1,DirectCadence.slot(start,start+10_000_000_000L));assertEquals(-1,DirectCadence.slot(start,start-1)) }
    @Test fun missedSlotsAreNotReplayed() { assertEquals(30,DirectCadence.slot(start,start+500_000_000L));assertEquals(31,DirectCadence.slot(start,DirectCadence.deadline(start,31))) }
    @Test fun completeMeasuredSyntheticFixtureQualifiesOnlyDiagnostic() { assertTrue(DirectSummary.valid60(measured())) }
    @Test fun noSourceCannotQualify() { assertFalse(DirectSummary.valid60(measured().copy(inputs=emptyList()))) }
    @Test fun noOutputCannotQualify() { assertFalse(DirectSummary.valid60(measured().copy(outputs=emptyList()))) }
    @Test fun wrongDimensionsCannotQualify() { assertFalse(DirectSummary.valid60(measured().copy(width=1280)));assertFalse(DirectSummary.valid60(measured().copy(height=720))) }
    @Test fun missingFooterCannotQualify() { assertFalse(DirectSummary.valid60(measured().copy(footer=false))) }
    @Test fun shortDurationCannotQualify() { assertFalse(DirectSummary.valid60(measured().copy(stopNs=start+9_999_999_999L))) }
    @Test fun duplicateSlotCannotQualify() { val m=measured();assertFalse(DirectSummary.valid60(m.copy(inputs=m.inputs.dropLast(1)+m.inputs.first()))) }
    @Test fun duplicatePtsCannotQualify() { val m=measured();assertFalse(DirectSummary.valid60(m.copy(outputs=m.outputs.dropLast(1)+m.outputs.first()))) }
    @Test fun unsuccessfulSwapCannotQualify() { val m=measured();assertFalse(DirectSummary.valid60(m.copy(inputs=m.inputs.mapIndexed { i,v -> if(i==10) v.copy(valid=false) else v }))) }
    @Test fun configBufferIsNotFrame() { val m=measured();assertFalse(DirectSummary.valid60(m.copy(outputs=m.outputs.map { it.copy(flags=2) }))) }
    @Test fun eosAndJournalLossRequired() { assertFalse(DirectSummary.valid60(measured().copy(eos=false)));assertFalse(DirectSummary.valid60(measured().copy(lost=1)));assertFalse(DirectSummary.valid60(measured().copy(error=true))) }
    @Test fun lateOutputDoesNotBecomeSteady60() { val m=measured();assertFalse(DirectSummary.valid60(m.copy(outputs=m.outputs.map { it.copy(timeNs=it.timeNs+1_000_000_000L) }))) }
    @Test fun microsecondsUsedAsNsCannotQualify() { val m=measured();assertFalse(DirectSummary.valid60(m.copy(inputs=m.inputs.map { it.copy(ptsUs=it.startNs) }))) }
    @Test fun swapCrossingSlotCannotQualify() { val m=measured();assertFalse(DirectSummary.valid60(m.copy(inputs=m.inputs.map { it.copy(endNs=it.endNs+20_000_000L) }))) }
    @Test fun swapAfterStopCannotQualify() { val m=measured();assertFalse(DirectSummary.valid60(m.copy(inputs=m.inputs.dropLast(1)+m.inputs.last().copy(endNs=m.stopNs)))) }
}
