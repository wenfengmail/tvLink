package dev.tvlink.receiver

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class CryptoCostAdmissionTest {
    private val self=CryptoTaskMetadata(true,1,CryptoComponent.SELF,CryptoComponent.SELF)
    private fun snapshot(tasks: List<CryptoTaskMetadata>?=listOf(self))=
        CryptoAdmissionSnapshot(true,false,true,tasks,1)
    @Test fun transientCreateThenStableResumeAndOneStart() {
        val gate=CryptoAdmissionGate()
        // onCreate observation does not consume the final resume gate.
        assertEquals("TASK_COUNT",snapshot(emptyList()).denial())
        assertEquals(0,gate.resumeCount)
        assertNull(gate.resume(snapshot()))
        assertNull(gate.start(snapshot()))
        assertTrue(gate.executed)
        assertEquals("DUPLICATE_START",gate.start(snapshot()))
    }
    @Test fun emptyUnavailableMultiAndForeignFailClosed() {
        assertEquals("TASK_QUERY_UNAVAILABLE",snapshot(null).denial())
        assertEquals("TASK_COUNT",snapshot(emptyList()).denial())
        assertEquals("TASK_COUNT",snapshot(listOf(self,self)).denial())
        assertEquals("FOREIGN_TASK",snapshot(listOf(self.copy(current=false))).denial())
        assertEquals("ACTIVITY_COUNT",snapshot(listOf(self.copy(activities=2))).denial())
        assertEquals("ACTIVITY_COUNT",snapshot(listOf(self.copy(activities=0))).denial())
    }
    @Test fun missingOrNonselfComponentsNeverAdmit() {
        for(c in listOf(CryptoComponent.NULL,CryptoComponent.NONSELF)) {
            assertEquals("BASE_NOT_SELF",snapshot(listOf(self.copy(base=c))).denial())
            assertEquals("TOP_NOT_SELF",snapshot(listOf(self.copy(top=c))).denial())
        }
    }
    @Test fun releaseRestoredAndNonidleReject() {
        assertEquals("NOT_DEBUG",snapshot().copy(debug=false).denial())
        assertEquals("RESTORED",snapshot().copy(restored=true).denial())
        assertEquals("OWN_NOT_IDLE",snapshot().copy(ownIdle=false).denial())
    }
    @Test fun rotationStopAndSecondResumeNeverExecuteAgain() {
        val gate=CryptoAdmissionGate()
        assertEquals("NOT_ADMITTED",gate.start(snapshot()))
        assertNull(gate.resume(snapshot()))
        gate.stop()
        assertEquals("STOPPED",gate.start(snapshot()))
        assertEquals("STOPPED",gate.resume(snapshot()))
        assertFalse(gate.executed)
        val resumed=CryptoAdmissionGate()
        assertNull(resumed.resume(snapshot()))
        assertEquals("REPEATED_RESUME",resumed.resume(snapshot()))
        assertEquals("NOT_ADMITTED",resumed.start(snapshot()))
    }
    @Test fun startRechecksTaskInsteadOfTrustingAdmission() {
        val gate=CryptoAdmissionGate()
        assertNull(gate.resume(snapshot()))
        assertEquals("TASK_COUNT",gate.start(snapshot(emptyList())))
        assertFalse(gate.executed)
    }
    @Test fun rejectedAdmissionHasOwnNonceAndNoClaimOrProbe() {
        val root=File(System.getProperty("user.dir")).let { if(it.name=="tv-receiver")it.parentFile else it }
        val base=File(root,".tooling/tmp/crypto-admission-${System.nanoTime()}")
        val first=CryptoAdmissionJournal(base)
        val second=CryptoAdmissionJournal(base)
        assertNotEquals(first.directory,second.directory)
        first.record("CREATE",snapshot(emptyList()),"WAIT_RESUME",false,false)
        first.record("RESUME_REJECT",snapshot(null),"TASK_QUERY_UNAVAILABLE",false,false)
        val text=File(first.directory,"admission.jsonl").readText()
        assertTrue(text.contains("\"task_count\":0"))
        assertTrue(text.contains("\"task_count\":-1"))
        assertTrue(text.contains("\"claimed\":false"))
        assertTrue(text.contains("\"probe_executed\":false"))
        assertFalse(File(first.directory,"terminal.json").exists())
        val tokens=File(base,"tokens")
        assertFalse(first.consumeToken(tokens,null))
        assertFalse(first.consumeToken(tokens,"../escape"))
        assertTrue(first.consumeToken(tokens,"c".repeat(32)))
        assertFalse(second.consumeToken(tokens,"c".repeat(32)))
        assertTrue(second.consumeToken(tokens,"d".repeat(32)))
    }
    @Test fun boundedJournalRejectsUncontrolledText() {
        val root=File(System.getProperty("user.dir")).let { if(it.name=="tv-receiver")it.parentFile else it }
        val journal=CryptoAdmissionJournal(File(root,".tooling/tmp/crypto-admission-bound-${System.nanoTime()}"))
        try { journal.record("CREATE",snapshot(),"private user text",false,false);fail() }
        catch(_: IllegalStateException) {}
        repeat(16) { journal.record("CREATE",snapshot(),"WAIT_RESUME",false,false) }
        try { journal.record("CREATE",snapshot(),"WAIT_RESUME",false,false);fail() }
        catch(_: IllegalStateException) {}
    }
    @Test fun journalPersistsOnlyFixedQueryFailureCategories() {
        val root=File(System.getProperty("user.dir")).let { if(it.name=="tv-receiver")it.parentFile else it }
        val journal=CryptoAdmissionJournal(File(root,".tooling/tmp/crypto-admission-errors-${System.nanoTime()}"))
        for(category in CryptoTaskQueryFailure.values()) {
            val observed=snapshot(if(category==CryptoTaskQueryFailure.NONE)listOf(self) else null)
                .copy(taskQueryFailure=category)
            journal.record("CREATE",observed,"WAIT_RESUME",false,false)
        }
        val lines=File(journal.directory,"admission.jsonl").readLines()
        assertEquals(CryptoTaskQueryFailure.values().size,lines.size)
        for((line,category) in lines.zip(CryptoTaskQueryFailure.values())) {
            assertTrue(line.contains("\"schema\":3"))
            assertTrue(line.contains("\"task_query_failure\":\"$category\""))
            assertTrue(line.contains("\"probe_executed\":false"))
            if(category!=CryptoTaskQueryFailure.NONE)assertTrue(line.contains("\"tasks\":null"))
            assertFalse(line.contains("message"))
            assertFalse(line.contains("stack"))
            assertFalse(line.contains("taskId"))
        }
    }
}
