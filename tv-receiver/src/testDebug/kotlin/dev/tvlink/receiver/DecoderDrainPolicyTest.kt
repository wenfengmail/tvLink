package dev.tvlink.receiver

import org.junit.Test
import org.junit.Assert.*
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch

class DecoderDrainPolicyTest {
    @get:Rule val temp=TemporaryFolder()
    @Test fun variantMustBeExplicit() { assertNull(DrainVariant.parse(null));assertNull(DrainVariant.parse("sync"));assertEquals(DrainVariant.async_original,DrainVariant.parse("async_original")) }
    @Test fun tokenWrongOrMissingRejected() { val l=DecoderDrainLease();assertNull(l.claim(temp.root,null,"sync_drain"));assertNull(l.claim(temp.root,"a".repeat(31),"sync_drain"));assertNull(l.claim(temp.root,"a".repeat(32),null)) }
    @Test fun claimExclusiveAndPermanent() {
        val l=DecoderDrainLease();val a="a".repeat(32);val b="b".repeat(32)
        assertNotNull(l.claim(temp.root,a,"sync_drain"));assertNull(l.claim(temp.root,b,"async_original"))
        l.release(false);assertNull(l.claim(temp.root,b,"async_original"));l.release(true)
        assertNull(l.claim(temp.root,a,"sync_drain"));assertNotNull(l.claim(temp.root,b,"async_original"))
    }
    @Test fun failedJoinCannotAuthorizeRelease() {
        val ready=CountDownLatch(1);val exit=CountDownLatch(1)
        val t=Thread { ready.countDown();exit.await() }.apply { start() };ready.await()
        try { assertFalse(DecoderDrainPolicy.join(listOf(t),1_000_000)) }
        finally { exit.countDown();t.join(1000) }
        assertTrue(DecoderDrainPolicy.join(listOf(t)))
    }
    @Test fun lateOrMissingQueueInvalid() {
        assertTrue(DecoderDrainPolicy.valid(100,100,101,true));assertFalse(DecoderDrainPolicy.valid(100,100,101,false))
        assertFalse(DecoderDrainPolicy.valid(100,100_000_100,100_000_101,true))
        assertFalse(DecoderDrainPolicy.valid(100,100,200_000_100,true))
    }
    @Test fun actualAssetDefaultParserHasOriginalPtsAndDue() {
        val file=File("src/debug/assets/"+LocalReplayFixture.ASSET)
        assertEquals(3597,LocalReplayFixture.validate({file.inputStream()}))
        LocalReplayFixture(file.inputStream()).use { f -> var n=0;while(true) { val a=f.next() ?: break;assertEquals(a.originalPtsUs,a.frame.ptsUs);assertEquals((a.originalPtsUs-f.firstPtsUs)*1000,a.relativeDueNs);n++ };assertEquals(3597,n) }
    }
}
