package dev.tvlink.phone

import android.os.Binder
import dev.tvlink.protocol.SecureLink
import dev.tvlink.protocol.TargetReadiness
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicReference

/** Exercises the actual Activity entry point on a real authenticated loopback control link. */
class PhoneUiReturnTest {
    private class Fixture : AutoCloseable {
        val pool = Executors.newCachedThreadPool()
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val socket = Socket(server.inetAddress, server.localPort)
        val tv: SecureLink
        val phone: SecureLink
        val events = LinkedBlockingQueue<PhoneProbeSession.Event>()
        val inputs = LinkedBlockingQueue<dev.tvlink.protocol.Control>()
        var allowInput = false
        val stopped = CountDownLatch(1)
        val session: PhoneProbeSession
        val run: Any
        val worker: ThreadPoolExecutor
        val target: AtomicReference<Any?>
        val release = CountDownLatch(1)
        init {
            val code = SecureLink.newCode()
            val accept = pool.submit<SecureLink> { SecureLink.authenticate(server.accept(), code, false) }
            phone = SecureLink.authenticate(socket, code, true)
            tv = accept.get(2, TimeUnit.SECONDS)
            code.fill(0)
            val shell = Proxy.newProxyInstance(IShellDiagnostics::class.java.classLoader,
                arrayOf(IShellDiagnostics::class.java)) { _, method, args ->
                if (method.name == "input" && allowInput) {
                    inputs.add(dev.tvlink.protocol.Control.entries[args[1] as Int]); return@newProxyInstance true
                }
                error("Unexpected shell call: ${method.name}")
            } as IShellDiagnostics
            session = PhoneProbeSession(shell, "", byteArrayOf(), { events.add(it) }, { stopped.countDown() },
                paired = dev.tvlink.pair.PairedConnection.Connection(socket, phone))
            field(session, "currentLink").set(session, phone)
            @Suppress("UNCHECKED_CAST")
            target = field(session, "target").get(session) as AtomicReference<Any?>
            worker = field(session, "control").get(session) as ThreadPoolExecutor
            run = newRun(71)
            target.set(run)
            val rebind = field(run, "rebind").get(run) as dev.tvlink.protocol.MediaRebindState
            assertTrue(rebind.configIdr(1, true)); assertTrue(rebind.firstFrame(rebind.binding))
            assertTrue(readiness().firstFrame(71, 0, 100))
        }
        fun newRun(id: Long): Any {
            // Binder is an opaque immutable owner token here; no platform/native method is invoked.
            val unsafeType = Class.forName("sun.misc.Unsafe")
            val uf = unsafeType.getDeclaredField("theUnsafe").apply { isAccessible = true }
            val binder = unsafeType.getMethod("allocateInstance", Class::class.java).invoke(uf.get(null), Binder::class.java) as Binder
            val type = Class.forName("dev.tvlink.phone.PhoneProbeSession\$Run")
            return type.getDeclaredConstructor(java.lang.Long.TYPE, String::class.java, Binder::class.java).apply { isAccessible = true }.newInstance(id, phone.sessionId, binder)
        }
        fun readiness() = field(run, "readiness").get(run) as TargetReadiness
        fun blockWorker() {
            val entered = CountDownLatch(1)
            worker.execute { entered.countDown(); check(release.await(3, TimeUnit.SECONDS)) }
            assertTrue(entered.await(1, TimeUnit.SECONDS))
        }
        fun drain() { release.countDown(); worker.submit {}.get(2, TimeUnit.SECONDS) }
        override fun close() { release.countDown(); session.close(); phone.close(); tv.close(); server.close(); pool.shutdownNow() }
    }
    private companion object {
        fun field(value: Any, name: String) = value.javaClass.getDeclaredField(name).apply { isAccessible = true }
    }

    @Test(timeout = 5000) fun `return entry returns while worker blocked revokes input and sends once on worker BitsUT`() {
        Fixture().use { f ->
            f.blockWorker()
            val caller = Thread.currentThread()
            val exitingThread = AtomicReference<Thread>()
            // Observe the product STOP/INTENT/close path through its receipt callback.
            field(f.session, "receipt").set(f.session, dev.tvlink.protocol.TerminalReceipt(null) {
                if (it.contains("\"stage\":\"INTENT\"") && it.contains("\"reason\":\"SUCCESS\"")) exitingThread.set(Thread.currentThread())
            })
            f.session.returnToWall(71)
            assertNull(f.session.inputRequest())
            assertFalse(f.readiness().firstFrame(71, 1, 100))
            f.session.input(dev.tvlink.protocol.TargetInput(dev.tvlink.protocol.Control.BACK), 71)
            repeat(3) { f.session.returnToWall(71) }
            assertEquals(1, f.worker.queue.size)
            assertFalse(field(f.run, "stop").get(f.run).let { it as TargetStopGate }.ended)
            f.drain()
            assertEquals(SecureLink.Type.TARGET_EXITING, f.tv.read().type)
            val end = f.tv.read()
            assertEquals(SecureLink.Type.END, end.type)
            assertEquals(dev.tvlink.protocol.MediaBinding(f.tv.sessionId, 71, 1, dev.tvlink.protocol.MediaBinding.Cause.INITIAL), dev.tvlink.protocol.MediaBinding.parse(end.bytes))
            assertNotNull(exitingThread.get())
            assertNotSame(caller, exitingThread.get())
            assertEquals(1, f.events.size)
            assertEquals(1L, f.stopped.count)
            assertTrue((field(f.run, "stop").get(f.run) as TargetStopGate).ended)
        }
    }

    @Test(timeout = 5000) fun `cancelled queued return cannot stop new owner BitsUT`() {
        Fixture().use { f ->
            f.blockWorker(); f.session.returnToWall(71)
            (field(f.run, "stop").get(f.run) as TargetStopGate).stop("cancelled", {}, {}, {}, {})
            f.drain()
            assertTrue(f.events.isEmpty())
            assertEquals(1L, f.stopped.count)
        }
    }

    @Test(timeout = 5000) fun `new request makes old queued return inert BitsUT`() {
        Fixture().use { f ->
            f.blockWorker(); f.session.returnToWall(71)
            val next = f.newRun(72); f.target.set(next)
            f.drain()
            assertFalse((field(next, "stop").get(next) as TargetStopGate).ended)
            assertTrue(f.events.isEmpty())
        }
    }

    @Test(timeout = 5000) fun `disconnected session invalidates queued return BitsUT`() {
        Fixture().use { f ->
            f.blockWorker(); f.session.returnToWall(71)
            f.session.close(); f.release.countDown()
            assertTrue(f.stopped.await(1, TimeUnit.SECONDS))
            assertTrue(f.worker.isShutdown)
            assertNull(f.session.inputRequest())
            assertNull((field(f.run, "stop").get(f.run) as TargetStopGate).error?.takeUnless { it == "SESSION_CLOSED" })
        }
    }

    @Test(timeout = 5000) fun `full queue fails closed without normal intent or waiting BitsUT`() {
        Fixture().use { f ->
            f.blockWorker(); repeat(16) { f.worker.execute {} }
            f.session.returnToWall(71)
            assertNull(f.session.inputRequest())
            assertTrue(f.stopped.await(1, TimeUnit.SECONDS))
            assertTrue(f.worker.isShutdown)
            assertEquals("SESSION_CLOSED", (field(f.run, "stop").get(f.run) as TargetStopGate).error)
        }
    }

    @Test(timeout = 5000) fun `shutdown rejects return and closes session BitsUT`() {
        Fixture().use { f ->
            f.worker.shutdown()
            f.session.returnToWall(71)
            assertNull(f.session.inputRequest())
            assertTrue(f.stopped.await(1, TimeUnit.SECONDS))
        }
    }

    @Test(timeout = 5000) fun `rebind releases accepted old pointer and rejects queued old generation UP BitsUT`() {
        Fixture().use { f ->
            f.allowInput = true
            f.session.input(dev.tvlink.protocol.TargetInput(dev.tvlink.protocol.Control.DOWN, 0.5f, 0.5f), 71, 1)
            f.drain(); assertEquals(dev.tvlink.protocol.Control.DOWN, f.inputs.poll())
            val state = field(f.run, "rebind").get(f.run) as dev.tvlink.protocol.MediaRebindState
            state.failure(state.binding.copy(cause = dev.tvlink.protocol.MediaBinding.Cause.WRITE), true, true)
            f.session.input(dev.tvlink.protocol.TargetInput(dev.tvlink.protocol.Control.UP, 0.5f, 0.5f), 71, 1)
            f.drain(); assertTrue(f.inputs.isEmpty())
            val release = f.session.javaClass.getDeclaredMethod("releasePointer", f.run.javaClass).apply { isAccessible = true }
            release.invoke(f.session, f.run)
            assertEquals(dev.tvlink.protocol.Control.CANCEL, f.inputs.poll()); assertFalse(field(f.run, "pointerDown").getBoolean(f.run))
            release.invoke(f.session, f.run); assertTrue(f.inputs.isEmpty())
        }
    }

    @Test fun `queued return disallows activation publication BitsUT`() {
        val gate = UiReturnSubmission()
        val queued = mutableListOf<Runnable>()
        gate.submit(Executor { queued.add(it) }, {}, { false }, { fail("stale action") }, { throw it })
        gate.allowActivation { fail("late active callback") }
        queued.single().run()
    }
    @Test(timeout = 5000) fun `confirmed end revokes input and emits bound END off caller before cleanup BitsUT`() {
        Fixture().use { f ->
            val caller = Thread.currentThread(); val endedBy = AtomicReference<Thread>()
            field(f.session, "receipt").set(f.session, dev.tvlink.protocol.TerminalReceipt(null) {
                if (it.contains("\"stage\":\"INTENT\"") && it.contains("\"reason\":\"SUCCESS\"")) endedBy.set(Thread.currentThread())
            })
            f.session.endSession(); assertNull(f.session.inputRequest())
            assertEquals(SecureLink.Type.TARGET_EXITING, f.tv.read().type)
            val end = f.tv.read(); assertEquals(SecureLink.Type.END, end.type)
            val token = dev.tvlink.protocol.MediaBinding.parse(end.bytes)
            assertEquals(f.tv.sessionId, token.session); assertEquals(71L, token.request)
            assertNotSame(caller, endedBy.get()); assertNotNull(endedBy.get())
            assertFalse((field(f.run, "rebind").get(f.run) as dev.tvlink.protocol.MediaRebindState).callback(token.generation))
        }
    }
}
