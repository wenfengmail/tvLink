package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AudioTcpObservationTest {
    private fun admit(g: AudioTcpAdmission, auth: Boolean = true, session: String? = "S", request: Long = 1,
        generation: Long = 1, current: Boolean = true) = g.admit(auth,session,"S",request,1,generation,1,current)
    @Test fun disabledAndReleaseNeverConsume() {
        assertFalse(admit(AudioTcpAdmission(true,false)))
        assertFalse(admit(AudioTcpAdmission(false,true)))
    }
    @Test fun requiresAuthenticationAndExactBinding() {
        val g=AudioTcpAdmission(true,true)
        assertFalse(admit(g,auth=false));assertFalse(admit(g,session=null));assertFalse(admit(g,session="other"))
        assertFalse(admit(g,request=2));assertFalse(admit(g,generation=2));assertFalse(admit(g,current=false))
        assertTrue(admit(g));assertFalse(admit(g))
    }
    @Test fun terminalRejectsOldCallbacks() {
        val g=AudioTcpAdmission(true,true);g.close();assertFalse(admit(g))
    }
    @Test fun independentBindingCanBeObservedOnce() {
        val g=AudioTcpAdmission(true,true);assertTrue(admit(g))
        assertTrue(g.admit(true,"S","S",2,2,1,1,true))
        assertFalse(g.admit(true,"S","S",2,2,1,1,true))
    }
    @Test fun sixtySecondsSixHundredSamplesNoCatchup() {
        val w=SessionTcpWindow(true,0)
        repeat(600) { assertTrue(w.admit(it*100_000_000L));assertFalse(w.admit(it*100_000_000L+1)) }
        assertFalse(w.admit(60_000_000_000L))
        val late=SessionTcpWindow(true,0);assertTrue(late.admit(0));assertTrue(late.admit(900_000_000L))
        assertFalse(late.admit(900_000_001L));assertFalse(late.admit(60_000_000_000L))
    }
    private class Fake(private val events: MutableList<String>, private val fail: Boolean = false): AudioTcpLifecycle.Observer {
        override fun close() { events.add("stop");if(fail)error("diagnostic") }
        override fun afterSocketClose() { events.add("descriptor");if(fail)error("diagnostic") }
    }
    @Test fun closeFirstNeverCreatesObserver() {
        val l=AudioTcpLifecycle<Fake>();val e=mutableListOf<String>()
        l.closeSocket { e.add("socket") };assertFalse(l.attach(true) { error("must not create") });assertEquals(listOf("socket"),e)
    }
    @Test fun stopSocketDescriptorOrderAndDuplicateCleanup() {
        val l=AudioTcpLifecycle<Fake>();val e=mutableListOf<String>()
        assertTrue(l.attach(true) { Fake(e) });assertFalse(l.attach(true) { error("duplicate") })
        l.closeSocket { e.add("socket") };l.closeSocket { error("duplicate close") }
        assertEquals(listOf("stop","socket","descriptor"),e)
    }
    @Test fun diagnosticFailureDoesNotCloseMediaOrBlockCleanup() {
        val l=AudioTcpLifecycle<Fake>();var closed=false
        assertFalse(l.attach(true) { error("open failure") });assertFalse(closed)
        l.closeSocket { closed=true };assertTrue(closed)
        val e=mutableListOf<String>();val f=AudioTcpLifecycle<Fake>();f.attach(true) { Fake(e,true) }
        f.closeSocket { e.add("socket") };assertEquals(listOf("stop","socket","descriptor"),e)
    }
    @Test fun socketExceptionStillReleasesDescriptor() {
        val e=mutableListOf<String>();val l=AudioTcpLifecycle<Fake>();l.attach(true) { Fake(e) }
        try { l.closeSocket { e.add("socket");error("socket failure") };fail() } catch (_: IllegalStateException) { }
        assertEquals(listOf("stop","socket","descriptor"),e)
    }
    @Test fun cancelRacingFactoryRetainsCleanupOwnership() {
        val l=AudioTcpLifecycle<Fake>();val e=mutableListOf<String>();val entered=CountDownLatch(1);val resume=CountDownLatch(1)
        val create=Thread { l.attach(true) { entered.countDown();check(resume.await(2,TimeUnit.SECONDS));Fake(e) } }
        create.start();assertTrue(entered.await(2,TimeUnit.SECONDS))
        val close=Thread { l.closeSocket { e.add("socket") } };close.start();resume.countDown()
        create.join(2000);close.join(2000);assertFalse(create.isAlive);assertFalse(close.isAlive)
        assertEquals(listOf("stop","socket","descriptor"),e);assertFalse(l.attach(true) { error("old callback") })
    }
    @Test(timeout=10000) fun realAudioProofBindObservesParentAndRejectsInvalidBindings() {
        val parent="A".repeat(32)
        val accepted=java.util.concurrent.CompletableFuture<SecureLink>()
        AudioListener(parent,7,{true},{accepted.complete(it)},{accepted.completeExceptionally(it)}).use { listener ->
            val offer=AudioOffer.parse(listener.offer.encode(),parent,7)
            listener.start()
            try {
                val socket=java.net.Socket()
                offer.connect(socket,java.net.InetAddress.getLoopbackAddress(),5000).use { phone ->
                    accepted.get(2,TimeUnit.SECONDS).use { tv ->
                        assertNotEquals(parent,phone.sessionId)
                        assertEquals(phone.sessionId,tv.sessionId)
                        assertSame(socket,phone.diagnosticSocket)
                        assertFalse(tv.diagnosticSocket.isClosed)
                        for(peer in listOf(phone,tv)) {
                            val g=AudioTcpAdmission(true,true)
                            fun bound(p: SecureLink? = peer, session: String? = offer.session,
                                request: Long = offer.request, generation: Long = offer.generation,
                                current: Boolean = true) = g.admitBound(p,session,parent,request,7,generation,1,current)
                            assertFalse(bound(p=null))
                            assertFalse(bound(session=peer.sessionId)) // reproduces the old observer rejection
                            assertFalse(bound(session="B".repeat(32)))
                            assertFalse(bound(request=8));assertFalse(bound(generation=2))
                            assertFalse(bound(current=false))
                            assertTrue(bound());assertFalse(bound())
                            val closed=AudioTcpAdmission(true,true);closed.close()
                            assertFalse(closed.admitBound(peer,parent,parent,7,7,1,1,true))
                        }
                        phone.write(SecureLink.Type.PING,7)
                        assertEquals(SecureLink.Type.PING,tv.read().type)
                    }
                }
            } finally { offer.erase() }
        }
    }

}
