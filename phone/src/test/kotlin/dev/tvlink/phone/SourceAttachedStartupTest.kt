package dev.tvlink.phone

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class SourceAttachedStartupTest {
    // 纯所有权标记，不能证明真实 Surface 或设备生命周期行为。
    private class Fixture {
        val events = mutableListOf<String>()
        val surface = Any()
        val display = Any()
        var surfaceReleases = 0
        var displayReleases = 0
        var transferred = false
        var alive = true
        var reject: String? = null
        var cancelAt: String? = null
        var deadAt: String? = null
        var cleanupFailure = false
        val startup = SourceAttachedStartup(surface) {
            assertSame(surface, it)
            surfaceReleases++
            events += "releaseSurface"
        }
        fun step(name: String) {
            events += name
            if (name == cancelAt) startup.cancel()
            if (name == deadAt) alive = false
            if (name == reject) throw IllegalStateException(name)
        }
        fun run(validate: () -> Unit = {}) = startup.run(
            validate = { step("validate"); validate() }, active = { alive },
            create = { step("create"); display },
            bind = { d, s -> assertSame(display, d); assertSame(surface, s); step("bind") },
            launchAndVerify = { d ->
                assertSame(display, d)
                check("bind" in events) { "Launch before Surface binding" }
                step("launch"); step("verify"); "fresh-task"
            },
            releaseDisplay = {
                assertSame(display, it); displayReleases++; events += "releaseDisplay"
                if (cleanupFailure) throw IllegalStateException("cleanup")
            },
            transfer = { d, s ->
                assertSame(display, d); assertSame(surface, s)
                step("transfer"); transferred = true
            },
        )
        fun failure(validate: () -> Unit = {}): Exception {
            try { run(validate); fail("Expected rejection") } catch (e: Exception) { return e }
            error("unreachable")
        }
        fun assertReleased(displays: Int) {
            assertEquals(1, surfaceReleases); assertEquals(displays, displayReleases)
            assertFalse(transferred)
            startup.cancel(); assertEquals(1, surfaceReleases)
        }
    }

    @Test fun `run binds before launch verifies then transfers BitsUT`() {
        val f = Fixture()
        assertEquals("fresh-task", f.run())
        assertEquals(listOf("validate", "create", "bind", "launch", "verify", "transfer"), f.events)
        assertTrue(f.transferred)
        assertEquals(0, f.surfaceReleases); assertEquals(0, f.displayReleases)
    }

    @Test fun `run wrong client UID releases incoming surface without creating display BitsUT`() {
        for (uid in listOf(0, 2000, 10101, 10102)) {
            val f = Fixture()
            f.failure { check(DebugSourcePolicy.callerAllowed(true, uid, 10100)) }
            assertEquals(listOf("validate", "releaseSurface"), f.events)
            f.assertReleased(0)
        }
    }

    @Test fun `run release build rejects even correct phone UID BitsUT`() {
        val f = Fixture()
        f.failure { check(DebugSourcePolicy.callerAllowed(false, 10100, 10100)) }
        f.assertReleased(0)
    }

    @Test fun `run qualification or create exception releases only incoming surface BitsUT`() {
        for (stage in listOf("validate", "create")) {
            val f = Fixture().apply { reject = stage }
            assertEquals(stage, f.failure().message)
            f.assertReleased(0)
        }
    }

    @Test fun `run bind launch verify and transfer exceptions release both resources BitsUT`() {
        for (stage in listOf("bind", "launch", "verify", "transfer")) {
            val f = Fixture().apply { reject = stage }
            assertEquals(stage, f.failure().message)
            f.assertReleased(1)
            assertEquals(listOf("releaseDisplay", "releaseSurface"), f.events.takeLast(2))
        }
    }

    @Test fun `cancel before dispatch releases exactly once and forbids later launch BitsUT`() {
        val f = Fixture()
        f.startup.cancel(); f.startup.cancel(); f.failure()
        assertEquals(listOf("releaseSurface"), f.events)
        f.assertReleased(0)
    }

    @Test fun `cancel at each startup boundary rolls back without transfer BitsUT`() {
        for (stage in listOf("validate", "create", "bind", "launch", "verify")) {
            val f = Fixture().apply { cancelAt = stage }
            f.failure()
            f.assertReleased(if (stage == "validate") 0 else 1)
            if (stage in listOf("validate", "create", "bind")) assertFalse("launch" in f.events)
        }
    }

    @Test fun `run dead owner before create prevents side effects BitsUT`() {
        val f = Fixture().apply { alive = false }
        f.failure(); f.assertReleased(0)
        assertEquals(listOf("releaseSurface"), f.events)
    }

    @Test fun `run owner death at each boundary rolls back before activation BitsUT`() {
        for (stage in listOf("validate", "create", "bind", "verify")) {
            val f = Fixture().apply { deadAt = stage }
            f.failure(); f.assertReleased(if (stage == "validate") 0 else 1)
        }
    }

    @Test fun `run cleanup failure still releases surface and preserves original exception BitsUT`() {
        val f = Fixture().apply { reject = "launch"; cleanupFailure = true }
        val e = f.failure()
        assertEquals("launch", e.message)
        assertEquals("cleanup", e.suppressed.single().message)
        f.assertReleased(1)
    }

    @Test fun `cancel after commit and duplicate run never release transferred surface BitsUT`() {
        val f = Fixture()
        f.run(); f.startup.cancel(); f.failure()
        assertTrue(f.transferred)
        assertEquals(0, f.surfaceReleases); assertEquals(0, f.displayReleases)
        assertEquals(1, f.events.count { it == "launch" })
        // 提交后仅 Target 清理拥有 Surface；启动事务不能重复释放。
    }

    @Test fun `cancel during running create aborts before bind without releasing in use surface BitsUT`() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val error = AtomicReference<Throwable?>()
        var surfaces = 0
        var displays = 0
        var bound = false
        val startup = SourceAttachedStartup(Any()) { surfaces++ }
        val thread = Thread {
            try {
                startup.run(validate = {}, active = { true }, create = {
                    entered.countDown(); check(resume.await(2, TimeUnit.SECONDS)); Any()
                }, bind = { _, _ -> bound = true }, launchAndVerify = { "unexpected" },
                    releaseDisplay = { displays++ }, transfer = { _, _ -> fail("Cancelled transfer") })
            } catch (e: Throwable) { error.set(e) }
        }
        thread.start()
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            startup.cancel()
            assertEquals(0, surfaces)
        } finally {
            resume.countDown(); thread.join(2000)
        }
        assertFalse(thread.isAlive)
        assertTrue(error.get() is IllegalStateException)
        assertFalse(bound); assertEquals(1, surfaces); assertEquals(1, displays)
    }
}
