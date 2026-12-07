package dev.tvlink.receiver

import android.content.ContextWrapper
import dev.tvlink.protocol.SecureLink
import dev.tvlink.protocol.SessionEndState
import dev.tvlink.pair.PairedConnection
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.*

class TvSessionEndTest {
    private class Fixture : AutoCloseable {
        val pool = Executors.newCachedThreadPool()
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val socket = Socket(server.inetAddress, server.localPort)
        val phone: SecureLink; val tv: SecureLink
        val result = LinkedBlockingQueue<String>()
        val authenticated = CountDownLatch(1)
        val session: TvProbeSession
        init {
            val code = SecureLink.newCode()
            val accepted = pool.submit<SecureLink> { SecureLink.authenticate(server.accept(), code, false) }
            phone = SecureLink.authenticate(socket, code, true); tv = accepted.get(2, TimeUnit.SECONDS)
            val context = object : ContextWrapper(null) {
                override fun getFilesDir(): File = File(System.getProperty("java.io.tmpdir"), "session-end-tv-${java.util.UUID.randomUUID()}").also { it.mkdirs() }
            }
            session = TvProbeSession(null, context, { SurfaceGeometry() }, {}, { _, _, _ -> }, { _, _ -> }, { _, _ -> },
                { authenticated.countDown() }, { result.add(it ?: "NORMAL") }, recoverSurface = { _, _ -> },
                paired = PairedConnection.Connection(tvSocket(tv), tv))
            session.listen(code); assertTrue(authenticated.await(1, TimeUnit.SECONDS))
        }
        private fun tvSocket(link: SecureLink): Socket = link.javaClass.getDeclaredField("socket").apply { isAccessible = true }.get(link) as Socket
        override fun close() { session.close(); phone.close(); tv.close(); server.close(); pool.shutdownNow() }
    }
    @Test(timeout = 5000) fun `wall request-zero confirmed return uses session END and awaits exact ACK`() {
        Fixture().use { f ->
            f.session.returnToWall(0)
            val end = f.phone.read(); assertEquals(SecureLink.Type.SESSION_END, end.type); assertEquals(0L, end.request)
            assertTrue(f.result.isEmpty()); assertNull(f.session.inputRequest())
            f.phone.write(SecureLink.Type.SESSION_END_ACK, bytes = end.bytes)
            assertEquals("NORMAL", f.result.poll(2, TimeUnit.SECONDS))
        }
    }
    @Test(timeout = 5000) fun `wall phone end ACK reaches phone before TV normal close`() {
        Fixture().use { f ->
            val token = SessionEndState(f.phone.sessionId, true).metadata()
            f.phone.write(SecureLink.Type.SESSION_END, bytes = token)
            val ack = f.phone.read(); assertEquals(SecureLink.Type.SESSION_END_ACK, ack.type); assertArrayEquals(token, ack.bytes)
            assertEquals("NORMAL", f.result.poll(2, TimeUnit.SECONDS))
        }
    }
    @Test(timeout = 5000) fun `wall unexpected EOF is session failure`() {
        Fixture().use { f ->
            f.phone.close(); val result = f.result.poll(2, TimeUnit.SECONDS)
            assertNotNull(result); assertNotEquals("NORMAL", result); assertTrue(result!!.contains("EOFException"))
        }
    }
    @Test(timeout = 5000) fun `active peer end waits phone RETURN and decoder release before session ACK`() {
        Fixture().use { f ->
            fun field(name: String) = f.session.javaClass.getDeclaredField(name).apply { isAccessible = true }
            (field("active").get(f.session) as java.util.concurrent.atomic.AtomicLong).set(71)
            field("rebind").set(f.session, dev.tvlink.protocol.MediaRebindState(f.tv.sessionId, 71, true))
            field("returnAlignment").set(f.session, ReturnAlignment(71))
            val released = field("videoDone").get(f.session) as java.util.concurrent.atomic.AtomicBoolean
            released.set(false)
            val token = SessionEndState(f.phone.sessionId, true).metadata()
            f.phone.write(SecureLink.Type.SESSION_END, bytes = token)
            assertEquals(SecureLink.Type.END, f.phone.read().type)
            assertEquals(SecureLink.Type.RETURN, f.phone.read().type)
            assertTrue(f.result.isEmpty())
            f.phone.write(SecureLink.Type.RETURN, 71)
            // A PING round trip proves control remains readable while decoder cleanup is pending.
            f.phone.write(SecureLink.Type.PING)
            assertTrue(f.result.isEmpty()); assertNull(f.session.inputRequest())
            released.set(true)
            val ack = f.phone.read(); assertEquals(SecureLink.Type.SESSION_END_ACK, ack.type)
            assertArrayEquals(token, ack.bytes); assertEquals("NORMAL", f.result.poll(2, TimeUnit.SECONDS))
        }
    }

}
