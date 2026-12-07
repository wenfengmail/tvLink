package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.*

class SessionEndTest {
    private val session = "A".repeat(32)
    private fun rejected(action: () -> Unit) { try { action(); fail("must reject") } catch (_: IllegalStateException) {} }
    @Test fun `cleanup is mandatory before any terminal write or normal close`() {
        val s = SessionEndState(session, true); s.request()
        assertNull(s.next()); assertFalse(s.complete())
        s.cleaned(); val end = s.next()!!; assertEquals(SecureLink.Type.SESSION_END, end.type)
        assertNull(s.next()); assertFalse(s.complete())
        s.receive(SecureLink.Message(SecureLink.Type.SESSION_END_ACK, 0, end.bytes)); assertTrue(s.complete())
    }
    @Test fun `peer initiates once and ACK flush precedes completion`() {
        val s = SessionEndState(session, false)
        s.receive(SecureLink.Message(SecureLink.Type.SESSION_END, 0, s.metadata(true)))
        assertNull(s.next()); assertFalse(s.complete()); s.cleaned()
        val ack = s.next()!!; assertEquals(SecureLink.Type.SESSION_END_ACK, ack.type)
        assertFalse(s.complete()); s.written(ack.type); assertTrue(s.complete())
    }
    @Test fun `concurrent sent ends need both ACK directions`() {
        val a = SessionEndState(session, true); val b = SessionEndState(session, false)
        a.request(); b.request(); a.cleaned(); b.cleaned()
        val ae = a.next()!!; val be = b.next()!!; a.receive(be); b.receive(ae)
        val aa = a.next()!!; val ba = b.next()!!
        a.receive(ba); assertFalse(a.complete()); a.written(aa.type); assertTrue(a.complete())
        b.written(ba.type); assertFalse(b.complete()); b.receive(aa); assertTrue(b.complete())
    }
    @Test fun `peer first coalesces unsent local request without second END`() {
        val s = SessionEndState(session, true); s.request(); s.cleaned()
        s.receive(SecureLink.Message(SecureLink.Type.SESSION_END, 0, s.metadata(false)))
        val ack = s.next()!!; assertEquals(SecureLink.Type.SESSION_END_ACK, ack.type)
        s.written(ack.type); assertNull(s.next()); assertTrue(s.complete())
    }
    @Test fun `full session direction version request and strict size validated`() {
        val valid = SessionEndState(session, true).metadata(false)
        val wrongSession = SessionEndState("B".repeat(32), false).metadata()
        val wrongRole = SessionEndState(session, true).metadata()
        val wrongVersion = valid.clone().also { it[4] = 2 }
        val wrongMagic = valid.clone().also { it[0] = 0 }
        for (bytes in listOf(wrongSession, wrongRole, wrongVersion, wrongMagic, valid.copyOf(37), valid + 0)) {
            rejected { SessionEndState(session, true).receive(SecureLink.Message(SecureLink.Type.SESSION_END, 0, bytes)) }
        }
        rejected { SessionEndState(session, true).receive(SecureLink.Message(SecureLink.Type.SESSION_END, 71, valid)) }
    }
    @Test fun `unsolicited ACK replay and late messages cannot finish or reactivate`() {
        val s = SessionEndState(session, true)
        rejected { s.receive(SecureLink.Message(SecureLink.Type.SESSION_END_ACK, 0, s.metadata())) }
        val end = SecureLink.Message(SecureLink.Type.SESSION_END, 0, s.metadata(false))
        s.receive(end); rejected { s.receive(end) }; s.cleaned()
        val ack = s.next()!!; s.written(ack.type); rejected { s.receive(end) }
    }
    @Test fun `failed write cannot yield normal completion`() {
        val s = SessionEndState(session, true); s.request(); s.cleaned(); val end = s.next()!!
        s.fail(); rejected { s.receive(SecureLink.Message(SecureLink.Type.SESSION_END_ACK, 0, end.bytes)) }
        assertFalse(s.complete()); assertNull(s.next())
    }
    @Test fun `old enum ordinals remain stable`() {
        assertEquals(31, SecureLink.Type.END.ordinal); assertEquals(33, SecureLink.Type.MEDIA_REBIND_BOUND.ordinal)
        assertEquals(34, SecureLink.Type.SESSION_END.ordinal); assertEquals(35, SecureLink.Type.SESSION_END_ACK.ordinal)
    }
    private class Pair : AutoCloseable {
        val pool = Executors.newCachedThreadPool()
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val socket = Socket(server.inetAddress, server.localPort)
        val a: SecureLink; val b: SecureLink
        init {
            val code = SecureLink.newCode()
            val remote = pool.submit<SecureLink> { SecureLink.authenticate(server.accept(), code, false) }
            a = SecureLink.authenticate(socket, code, true); b = remote.get(2, TimeUnit.SECONDS); code.fill(0)
        }
        override fun close() { a.close(); b.close(); server.close(); pool.shutdownNow() }
    }
    @Test(timeout = 5000) fun `real authenticated socket peer-first ACK then EOF is normal only with receipt`() {
        Pair().use { p ->
            val done = CountDownLatch(1); val errors = LinkedBlockingQueue<Throwable>()
            SessionEndExchange(p.a, true, { done.countDown(); p.a.close() }, { errors.add(it) }).use { exchange ->
                p.b.write(SecureLink.Type.SESSION_END, bytes = exchange.state.metadata(false))
                exchange.receive(p.a.read()) { exchange.cleaned() }
                val ack = p.b.read(); assertEquals(SecureLink.Type.SESSION_END_ACK, ack.type)
                assertArrayEquals(exchange.state.metadata(false), ack.bytes)
                assertTrue(done.await(1, TimeUnit.SECONDS)); assertTrue(errors.isEmpty())
                try { p.b.read(); fail("socket must close") } catch (_: java.io.EOFException) {}
            }
        }
    }
    @Test(timeout = 5000) fun `real authenticated concurrent END and ACK close both sides`() {
        Pair().use { p ->
            val done = CountDownLatch(2); val errors = LinkedBlockingQueue<Throwable>()
            SessionEndExchange(p.a, true, { done.countDown(); p.a.close() }, { errors.add(it) }).use { a ->
                SessionEndExchange(p.b, false, { done.countDown(); p.b.close() }, { errors.add(it) }).use { b ->
                    a.request(); b.request(); a.cleaned(); b.cleaned()
                    val ae = p.b.read(); val be = p.a.read()
                    a.receive(be) {}; b.receive(ae) {}
                    val aa = p.b.read(); val ba = p.a.read()
                    a.receive(ba) {}; b.receive(aa) {}
                    assertTrue(done.await(1, TimeUnit.SECONDS)); assertTrue(errors.isEmpty())
                }
            }
        }
    }
    @Test(timeout = 5000) fun `terminal writer rejection fails closed`() {
        Pair().use { p ->
            val errors = LinkedBlockingQueue<Throwable>(); val done = CountDownLatch(1)
            val e = SessionEndExchange(p.a, true, { done.countDown() }, { errors.add(it) })
            e.close(); e.request(); e.cleaned()
            assertTrue(errors.poll(1, TimeUnit.SECONDS) is RejectedExecutionException)
            assertEquals(1L, done.count); assertFalse(e.state.complete())
        }
    }
    @Test(timeout = 5000) fun `raw EOF without SESSION_END remains exceptional`() {
        Pair().use { p ->
            p.b.close()
            try { p.a.read(); fail("EOF must fail") } catch (_: java.io.EOFException) {}
            assertFalse(SessionEndState(p.a.sessionId, true).complete())
        }
    }
    @Test(timeout = 5000) fun `corrupt encrypted record and actual read timeout remain failures`() {
        Pair().use { p ->
            p.socket.soTimeout = 50 // Test socket only; production control timeout remains 5000ms.
            try { p.a.read(); fail("timeout must fail") } catch (_: java.net.SocketTimeoutException) {}
            val remote = SecureLink::class.java.getDeclaredField("socket").apply { isAccessible = true }.get(p.b) as Socket
            val raw = java.io.DataOutputStream(remote.getOutputStream())
            raw.writeInt(25); raw.write(ByteArray(25)); raw.flush()
            try { p.a.read(); fail("GCM corruption must fail") } catch (_: javax.crypto.AEADBadTagException) {}
            assertFalse(SessionEndState(p.a.sessionId, true).complete())
        }
    }
    @Test(timeout = 5000) fun `full terminal queue rejection never emits normal close`() {
        Pair().use { p ->
            val errors = LinkedBlockingQueue<Throwable>(); val done = CountDownLatch(1)
            SessionEndExchange(p.a, true, { done.countDown() }, { errors.add(it) }).use { e ->
                val worker = e.javaClass.getDeclaredField("worker").apply { isAccessible = true }.get(e) as ThreadPoolExecutor
                val entered = CountDownLatch(1); val release = CountDownLatch(1)
                worker.execute { entered.countDown(); release.await(2, TimeUnit.SECONDS) }
                assertTrue(entered.await(1, TimeUnit.SECONDS)); repeat(4) { worker.execute {} }
                e.request(); e.cleaned()
                assertTrue(errors.poll(1, TimeUnit.SECONDS) is RejectedExecutionException)
                assertFalse(e.state.complete()); assertEquals(1L, done.count); release.countDown()
            }
        }
    }

}
