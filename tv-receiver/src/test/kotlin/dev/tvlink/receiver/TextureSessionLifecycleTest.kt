package dev.tvlink.receiver

import org.junit.Assert.*
import org.junit.Test

/** 独立离线生命周期 oracle；不验证已撤回的 TV runtime 接入。 */
class TextureSessionLifecycleTest {
    private class LifecycleOracle(private val stopped: () -> Unit = {}) : AutoCloseable {
        private var observer: TextureSurfaceLease? = null
        private var closed = false
        private var input: Long? = 1L

        fun registerObserver(value: TextureSurfaceLease) {
            check(observer == null && !closed)
            observer = value
        }

        fun inputRequest(): Long? = input

        override fun close() {
            if (closed) return
            closed = true
            input = null
            // 关闭只撤输入，不能替 decoder 产生成功 release ACK。
            stopped()
        }
    }
    @Test fun `standalone oracle close revokes input without acknowledging pending decoder BitsUT`() {
        var stopped = false; var freed = false
        val leases = TextureSurfaceLease(); val surface = Any(); val decoder = Any()
        leases.register(surface); leases.attachAttempt(surface, decoder, 1, 1)
        LifecycleOracle { stopped = true }.use { current ->
            current.registerObserver(leases)
            assertNotNull(current.inputRequest())
            leases.retire(surface) { freed = true }
            current.close()
            assertTrue(stopped); assertNull(current.inputRequest())
            assertTrue(leases.hasLeases()); assertFalse(freed)
            leases.released(decoder, false); assertFalse(freed)
            leases.released(decoder, true); assertTrue(freed)
        }
    }
    @Test fun `standalone oracle null observer close remains valid BitsUT`() {
        var stopped = 0
        LifecycleOracle { stopped++ }.use { current ->
            current.close(); current.close()
            assertEquals(1, stopped); assertNull(current.inputRequest())
        }
    }
    @Test fun `standalone oracle rejects observer replacement BitsUT`() {
        LifecycleOracle().use { current ->
            current.registerObserver(TextureSurfaceLease())
            try { current.registerObserver(TextureSurfaceLease()); fail("observer replaced") }
            catch (_: IllegalStateException) { }
        }
    }
}
