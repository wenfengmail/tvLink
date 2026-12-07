package dev.tvlink.receiver

import org.junit.Assert.*
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.Rule
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest

class LocalReplayFixtureTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun bytes(firstFlags: Int = 1, secondId: Long = 7, secondPts: Long = 1_026_052): ByteArray {
        val result = ByteArrayOutputStream()
        DataOutputStream(result).use { out ->
            out.writeLong(0x54564c5230303031L); out.writeInt(1); out.writeInt(2)
            out.writeLong(2492782223314978015L); out.writeLong(1_000_000)
            for (nal in listOf(0x67, 0x68)) { out.writeInt(5); out.write(byteArrayOf(0,0,0,1,nal.toByte())) }
            out.writeLong(6); out.writeLong(1_000_000); out.writeInt(firstFlags); out.writeLong(0); out.writeInt(6)
            out.write(byteArrayOf(0,0,0,1,if(firstFlags == 1) 0x65 else 0x41, 0x11))
            out.writeLong(secondId); out.writeLong(secondPts); out.writeInt(0); out.writeLong((secondPts-1_000_000)*1000); out.writeInt(6)
            out.write(byteArrayOf(0,0,0,1,0x41,0x12))
        }
        return result.toByteArray()
    }
    private fun hash(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private fun validate(b: ByteArray, expected: ByteArray = b) = LocalReplayFixture.validate({ ByteArrayInputStream(b) }, hash(expected), expected.size.toLong())
    private fun fails(block: () -> Unit) { assertThrows(Exception::class.java) { block() } }
    @Test fun keepsOriginalPtsIdFlagsAndPayload() {
        val raw = bytes(); assertEquals(2, validate(raw))
        LocalReplayFixture(ByteArrayInputStream(raw)).use {
            val first = it.next()!!; val second = it.next()!!
            assertEquals(6, first.frame.id); assertEquals(1_000_000, first.frame.ptsUs); assertEquals(1, first.flags)
            assertEquals(7, second.frame.id); assertEquals(1_026_052, second.frame.ptsUs); assertEquals(26_052_000, second.relativeDueNs)
            val copy = java.nio.ByteBuffer.allocate(6); second.frame.copyTo(copy)
            assertArrayEquals(byteArrayOf(0,0,0,1,0x41,0x12), copy.array()); assertNull(it.next())
        }
    }
    @Test fun tamperedPayloadFailsHash() { val original=bytes(); val b=original.clone(); b[b.lastIndex]=0x13; fails { validate(b,original) } }
    @Test fun truncatedAuFails() { val raw=bytes(); fails { validate(raw.copyOf(raw.size-1),raw) } }
    @Test fun trailingBytesFail() { val raw=bytes(); fails { validate(raw+byteArrayOf(1)) } }
    @Test fun invalidLengthFailsWithoutAllocation() {
        val raw=bytes(); java.nio.ByteBuffer.wrap(raw).putInt(78,Int.MAX_VALUE); fails { validate(raw) }
    }
    @Test fun negativeIdFails() { fails { validate(bytes(secondId=-7)) } }
    @Test fun negativePtsFails() { fails { validate(bytes(secondPts=-1)) } }
    @Test fun firstMustBeRealIdr() { fails { validate(bytes(firstFlags=0)) } }
    @Test fun flagsCannotLieAboutNal() { val raw=bytes(); raw[86]=0x41; fails { validate(raw) } }
    @Test fun originalIdsStrictlySorted() { fails { validate(bytes(secondId=6)) } }
    @Test fun originalPtsStrictlySorted() { fails { validate(bytes(secondPts=1_000_000)) } }
    @Test fun dueCannotResamplePts() {
        val raw=bytes(); java.nio.ByteBuffer.wrap(raw).putLong(70,1); fails { validate(raw) }
    }
    @Test fun csdTypesCannotChange() { val raw=bytes(); raw[40]=0x68; fails { validate(raw) } }
    @Test fun hardByteLimit() { fails { LocalReplayFixture.validate({ByteArrayInputStream(bytes())},"",96L*1024*1024+1) } }
    @Test fun absoluteDueAndLatenessNeverReset() {
        val run=LocalReplayRun(); run.start(500)
        assertEquals(26_052_500,run.due(26_052_000)); assertEquals(100_000_001,run.lateness(500,100_000_501))
        assertFalse(run.validSubmission(500,100_000_500,100_000_501,true))
        assertEquals(500,run.originNs)
    }
    @Test fun submissionCannotIgnoreInputDeadlineOrFailure() {
        val run=LocalReplayRun();run.start(500)
        assertTrue(run.validSubmission(500,500,1000,true))
        assertFalse(run.validSubmission(500,500,200_000_500,true)); assertFalse(run.validSubmission(500,500,1000,false))
    }
    @Test fun cancellationCannotRestartOrSubmit() {
        val run=LocalReplayRun();run.start(500);run.stop()
        assertFalse(run.current());assertFalse(run.validSubmission(500,500,1000,true));fails {run.start(600)};fails {run.due(0)}
    }
    @Test fun cancelBeforeStartIsFailClosed() { val run=LocalReplayRun();run.stop();fails {run.start(500)} }
    @Test fun clockCanOnlyStartOnce() { val run=LocalReplayRun();run.start(500);fails {run.start(600)};assertEquals(500,run.originNs) }
    @Test fun runDirectoriesCannotBeReused() {
        val base=temporary.newFolder(); val name="abcdef0123456789abcdef0123456789"
        assertTrue(LocalReplayRun.directory(base,name).isDirectory);fails {LocalReplayRun.directory(base,name)}
        fails {LocalReplayRun.directory(base,"../other")}
    }
}
