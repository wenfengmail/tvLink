package dev.tvlink.receiver

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class CryptoCostTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun temp(name: String)=tmp.newFolder(name)
    @Test fun planAndNonceBoundaries() {
        assertEquals(4624,CryptoCostPlan.TOTAL)
        assertEquals(16,CryptoCostPlan.nonce(16).last().toInt())
        assertEquals(12,CryptoCostPlan.nonce(0).size)
        assertFalse(CryptoCostPlan.nonce(0).contentEquals(CryptoCostPlan.nonce(1)))
        for(n in listOf(-1L,Long.MAX_VALUE))try { CryptoCostPlan.nonce(n);fail() }catch(_: IllegalArgumentException) {}
        assertTrue(CryptoCostPlan.PER_SIZE*(65536+16)<32*1024*1024)
    }
    @Test fun onlyDebugIdleExclusiveFreshEntry() {
        assertTrue(CryptoCostPlan.allowed(true,false,true,true))
        assertFalse(CryptoCostPlan.allowed(false,false,true,true))
        assertFalse(CryptoCostPlan.allowed(true,true,true,true))
        assertFalse(CryptoCostPlan.allowed(true,false,false,true))
        assertFalse(CryptoCostPlan.allowed(true,false,true,false))
    }
    @Test fun oneUseLeaseAndUnsafeJoinRetainsExclusion() {
        val lease=CryptoCostLease();val base=temp("lease-${System.nanoTime()}")
        val token="a".repeat(32);assertNull(lease.claim(base,"bad"))
        assertNotNull(lease.claim(base,token));lease.release(false)
        assertNull(lease.claim(base,"b".repeat(32)));lease.release(true)
        assertNull(lease.claim(base,token));assertNotNull(lease.claim(base,"b".repeat(32)))
    }
    @Test fun cancellationHasHonestCompleteFooter() {
        val run=CryptoCostRun(stop=AtomicBoolean(true));run.execute()
        assertEquals("cancelled",run.reason);assertEquals(0,run.rows.size);assertTrue(run.cleared)
        val dir=temp("cancel");run.seal(dir,true)
        assertTrue(File(dir,"terminal.json").readText().contains("\"completed\":0"))
    }
    @Test fun deadlineAndUnjoinedSeal() {
        var now=0L;val run=CryptoCostRun(clock={ now+=CryptoCostPlan.LIMIT_NS;now })
        run.execute();assertEquals("timeout",run.reason);assertTrue(run.cleared)
        try { run.seal(temp("timeout"),false);fail() }catch(_: IllegalStateException) {}
    }
    @Test fun numericSyntheticDatasetIndependentOfKeys() {
        assertArrayEquals(CryptoCostPlan.clear(1024,0),CryptoCostPlan.clear(1024,0))
        assertFalse(CryptoCostPlan.clear(1024,0).contentEquals(CryptoCostPlan.clear(1024,1)))
    }
    @Test fun actualHostABABWithEveryByteVerificationAndBadTags() {
        val bean=Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
        val api=Class.forName("com.sun.management.ThreadMXBean")
        val meter=object: CryptoCostMeter {
            override fun cpu(): Long=runCatching { api.getMethod("getCurrentThreadCpuTime").invoke(bean) as Long }.getOrDefault(-1L)
            override fun allocated(): Long=runCatching {
                api.getMethod("getThreadAllocatedBytes",java.lang.Long.TYPE).invoke(bean,Thread.currentThread().id) as Long
            }.getOrDefault(-1L)
        }
        val run=CryptoCostRun(meter);run.execute()
        val dir=temp("host-benchmark")
        run.seal(dir,true)
        assertEquals("success",run.reason);assertEquals(4624,run.encrypted)
        assertEquals(4624,run.attempted);assertEquals(16,run.rejectedTags)
        assertEquals(listOf("A","B","A","B"),run.rows.groupBy { it.block }.values.map { it.first().variant })
        assertEquals(4096,run.rows.count { it.phase=="warm" });assertEquals(512,run.rows.count { it.phase=="warmup" })
        assertEquals(16,run.rows.count { it.phase=="cold" })
    }
}
