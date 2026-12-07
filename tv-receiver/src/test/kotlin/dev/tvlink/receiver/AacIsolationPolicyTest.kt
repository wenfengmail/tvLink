package dev.tvlink.receiver

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class AacIsolationPolicyTest {
    private fun reject(block: ()->Unit) {try {block();fail("expected rejection")} catch(e: IllegalStateException) {} catch(e: IllegalArgumentException) {}}
    @Test fun rationalSlotsDoNotAccumulateRounding() {
        assertEquals(21_333_333L,AacIsolationPolicy.due(0,1));assertEquals(64_000_000L,AacIsolationPolicy.due(0,3))
        assertEquals(9_984_000_000L,AacIsolationPolicy.due(0,468));assertEquals(10_005_333_333L,AacIsolationPolicy.due(0,469))
        assertFalse(AacIsolationPolicy.missed(0,0,21_333_332));assertTrue(AacIsolationPolicy.missed(0,0,21_333_333));assertTrue(AacIsolationPolicy.missed(0,0,90_000_000))
    }
    @Test fun pendingLimitAndOriginalAge() {
        val p=AacIsolationPending();repeat(3) {p.add(AacIsolationPending.Input(it,it.toLong(),it.toLong(),it.toLong()))}
        reject {p.admit(3)};p.checkAge(79_999_999);reject {p.checkAge(80_000_000)};reject {p.checkAge(-1)}
    }
    @Test fun actualLaterInputCountAndPtsRejection() {
        val p=AacIsolationPending();repeat(3) {p.add(AacIsolationPending.Input(it,0,1,2))}
        reject {p.output(-1,3)};reject {p.output(99,3)}
        assertEquals(2,p.output(0,3).second);assertEquals(1,p.output(AacIsolationPolicy.pts(1),4).second)
        reject {p.output(0,5)};assertEquals(0,p.output(AacIsolationPolicy.pts(2),6).second)
    }
    @Test fun unknownAndOutOfOrderRejected() {
        val p=AacIsolationPending();p.add(AacIsolationPending.Input(0,0,0,0));p.add(AacIsolationPending.Input(1,0,0,0));p.output(AacIsolationPolicy.pts(1),1);reject {p.output(0,2)}
    }
    @Test fun admissionAgeIncludesInputCall() {
        reject {AacIsolationPending().add(AacIsolationPending.Input(0,0,1,80_000_000))}
        reject {AacIsolationPending().add(AacIsolationPending.Input(0,2,1,3))}
    }
    @Test fun tokenClaimDuplicateAndCleanupTimeoutRetainsLease() {
        val base=Files.createTempDirectory("aac-isolation-claim").toFile()
        try {
            val lease=AacIsolationLease();val a="a".repeat(32);val b="b".repeat(32)
            assertFalse(lease.claim(base,"short"));assertTrue(lease.claim(base,a));assertFalse(lease.claim(base,b))
            lease.acknowledge(false,1);assertFalse(lease.claim(base,b));lease.acknowledge(true,2_000_000_001);assertFalse(lease.claim(base,b))
            lease.acknowledge(true,2_000_000_000);assertFalse(lease.claim(base,a));assertTrue(lease.claim(base,b))
        } finally {base.deleteRecursively()}
    }
    @Test fun cancelJoinStopReleaseShareTwoSecondBudget() {
        assertEquals(1_500_000_000L,AacIsolationCleanup.remaining(10,500_000_010))
        assertEquals(0L,AacIsolationCleanup.remaining(10,2_000_000_011))
        assertTrue(AacIsolationCleanup.acknowledged(10,2_000_000_010,false,true))
        assertFalse(AacIsolationCleanup.acknowledged(10,2_000_000_011,false,true))
        assertFalse(AacIsolationCleanup.acknowledged(10,11,true,true))
        assertFalse(AacIsolationCleanup.acknowledged(10,11,false,false))
        assertFalse(AacIsolationCleanup.acknowledged(10,9,false,true))
    }
    @Test fun packedHeaderAndLengthBounds() {
        fun packed(size: Int)= "AACI".toByteArray()+byteArrayOf(0,0,1,0xd5.toByte())+(0 until 469).flatMap {(byteArrayOf((size shr 8).toByte(),size.toByte())+ByteArray(size)).toList()}.toByteArray()
        assertEquals(469,AacIsolationPolicy.unpack(packed(1)).size);assertEquals(2048,AacIsolationPolicy.unpack(packed(2048))[0].size)
        reject {AacIsolationPolicy.unpack(packed(0))};reject {AacIsolationPolicy.unpack(packed(2049))};reject {AacIsolationPolicy.unpack(packed(1).dropLast(1).toByteArray())}
        reject {AacIsolationPolicy.unpack(packed(1)+byteArrayOf(0))};reject {AacIsolationPolicy.unpack(ByteArray(8))}
    }
}
