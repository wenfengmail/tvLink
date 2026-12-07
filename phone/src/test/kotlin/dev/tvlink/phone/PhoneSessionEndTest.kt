package dev.tvlink.phone

import dev.tvlink.protocol.SecureLink
import dev.tvlink.protocol.SessionEndState
import dev.tvlink.pair.PairedConnection
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.*

class PhoneSessionEndTest {
    private class Fixture : AutoCloseable {
        val pool = Executors.newCachedThreadPool()
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val socket = Socket(server.inetAddress, server.localPort)
        val phone: SecureLink; val tv: SecureLink
        val result = LinkedBlockingQueue<String>()
        val events = LinkedBlockingQueue<PhoneProbeSession.Event>()
        val session: PhoneProbeSession
        init {
            val code = SecureLink.newCode()
            val accepted = pool.submit<SecureLink> { SecureLink.authenticate(server.accept(), code, false) }
            phone = SecureLink.authenticate(socket, code, true); tv = accepted.get(2, TimeUnit.SECONDS)
            val shell = Proxy.newProxyInstance(IShellDiagnostics::class.java.classLoader, arrayOf(IShellDiagnostics::class.java)) { _, method, _ ->
                error("wall must not call shell: ${method.name}")
            } as IShellDiagnostics
            session = PhoneProbeSession(shell, "", byteArrayOf(), { events.add(it) }, { result.add(it ?: "NORMAL") },
                paired = PairedConnection.Connection(socket, phone))
            session.connect("127.0.0.1", code)
            assertEquals(SecureLink.Type.WALL, tv.read().type)
            assertEquals(PhoneProbeSession.Event.Authenticated, events.poll(1, TimeUnit.SECONDS))
        }
        override fun close() { session.close(); phone.close(); tv.close(); server.close(); pool.shutdownNow() }
    }
    @Test(timeout = 5000) fun `wall run-null local confirmed end sends session request zero off caller then waits ACK`() {
        Fixture().use { f ->
            f.session.endSession(); f.session.endSession()
            val end = f.tv.read(); assertEquals(SecureLink.Type.SESSION_END, end.type); assertEquals(0L, end.request)
            assertArrayEquals(SessionEndState(f.tv.sessionId, true).metadata(), end.bytes)
            assertTrue(f.result.isEmpty()); assertNull(f.session.inputRequest())
            f.tv.write(SecureLink.Type.SESSION_END_ACK, bytes = end.bytes)
            assertEquals("NORMAL", f.result.poll(2, TimeUnit.SECONDS)); assertTrue(f.events.isEmpty())
        }
    }
    @Test(timeout = 5000) fun `wall peer end gets exact ACK and normal close`() {
        Fixture().use { f ->
            val token = SessionEndState(f.tv.sessionId, false).metadata()
            f.tv.write(SecureLink.Type.SESSION_END, bytes = token)
            val ack = f.tv.read(); assertEquals(SecureLink.Type.SESSION_END_ACK, ack.type); assertArrayEquals(token, ack.bytes)
            assertEquals("NORMAL", f.result.poll(2, TimeUnit.SECONDS))
        }
    }
    @Test(timeout = 5000) fun `wall abrupt EOF still reports failure`() {
        Fixture().use { f ->
            f.tv.close(); val result = f.result.poll(2, TimeUnit.SECONDS)
            assertNotNull(result); assertNotEquals("NORMAL", result); assertTrue(result!!.contains("EOFException"))
        }
    }
    @Test(timeout = 5000) fun `wrong session END fails instead of normalizing EOF`() {
        Fixture().use { f ->
            f.tv.write(SecureLink.Type.SESSION_END, bytes = SessionEndState("B".repeat(32), false).metadata())
            val result = f.result.poll(2, TimeUnit.SECONDS); assertNotNull(result); assertNotEquals("NORMAL", result)
        }
    }
    @Test(timeout = 5000) fun `active local end preserves intent END cleanup RETURN order before session END`() {
        Fixture().use { f ->
            val unsafeType = Class.forName("sun.misc.Unsafe")
            val uf = unsafeType.getDeclaredField("theUnsafe").apply { isAccessible = true }
            val binder = unsafeType.getMethod("allocateInstance", Class::class.java).invoke(uf.get(null), android.os.Binder::class.java)
            val type = Class.forName("dev.tvlink.phone.PhoneProbeSession\$Run")
            val run = type.getDeclaredConstructor(java.lang.Long.TYPE, String::class.java, android.os.Binder::class.java)
                .apply { isAccessible = true }.newInstance(71L, f.phone.sessionId, binder)
            @Suppress("UNCHECKED_CAST")
            val target = f.session.javaClass.getDeclaredField("target").apply { isAccessible = true }.get(f.session) as java.util.concurrent.atomic.AtomicReference<Any?>
            target.set(run)
            f.session.endSession(); assertNull(f.session.inputRequest())
            assertEquals(SecureLink.Type.TARGET_EXITING, f.tv.read().type)
            assertEquals(SecureLink.Type.END, f.tv.read().type)
            assertTrue(f.result.isEmpty())
            // Execute the real completion boundary only after the test's owned cleanup succeeded.
            f.session.javaClass.getDeclaredMethod("complete", SecureLink::class.java, type, Throwable::class.java)
                .apply { isAccessible = true }.invoke(f.session, f.phone, run, null)
            assertEquals(SecureLink.Type.RETURN, f.tv.read().type)
            val end = f.tv.read(); assertEquals(SecureLink.Type.SESSION_END, end.type); assertEquals(0L, end.request)
            assertTrue(f.result.isEmpty()); f.tv.write(SecureLink.Type.SESSION_END_ACK, bytes = end.bytes)
            assertEquals("NORMAL", f.result.poll(2, TimeUnit.SECONDS))
        }
    }

}
