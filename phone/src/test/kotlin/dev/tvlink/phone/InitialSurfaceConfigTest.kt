package dev.tvlink.phone

import org.junit.Assert.*
import org.junit.Test

class InitialSurfaceConfigTest {
    // 只验证初始配置和顺序，不模拟 Android 显示电源或真机生命周期。
    @Test fun `initialSurfaceConfig binds same valid surface before build BitsUT`() {
        val surface = Any()
        val config = Any()
        val events = mutableListOf<String>()
        var attached: Any? = null
        val result = initialSurfaceConfig(surface,
            isValid = { assertSame(surface, it); events += "valid"; true },
            setSurface = { attached = it; events += "setSurface" },
            build = { assertSame(surface, attached); events += "build"; config })
        assertSame(config, result)
        assertEquals(listOf("valid", "setSurface", "build"), events)
    }

    @Test fun `initialSurfaceConfig null preserves original build without surface calls BitsUT`() {
        val config = Any()
        var builds = 0
        assertSame(config, initialSurfaceConfig<Any, Any>(null,
            isValid = { fail("Null must not be validated"); false },
            setSurface = { fail("Null must not be attached") },
            build = { builds++; config }))
        assertEquals(1, builds)
    }

    @Test fun `initialSurfaceConfig invalid surface forbids setter and build BitsUT`() {
        val error = failure {
            initialSurfaceConfig(Any(), isValid = { false },
                setSurface = { fail("Invalid Surface must not be attached") },
                build = { fail("Invalid Surface must not be built") })
        }
        assertEquals("Invalid initial Surface", error.message)
    }

    @Test fun `initialSurfaceConfig validation failure propagates before setter and build BitsUT`() {
        val expected = IllegalStateException("validation")
        assertSame(expected, failure {
            initialSurfaceConfig(Any(), isValid = { throw expected },
                setSurface = { fail("Validation failed") }, build = { fail("Validation failed") })
        })
    }

    @Test fun `initialSurfaceConfig setter failure propagates without build or retry BitsUT`() {
        val expected = IllegalStateException("setter")
        var attempts = 0
        assertSame(expected, failure {
            initialSurfaceConfig(Any(), isValid = { true },
                setSurface = { attempts++; throw expected }, build = { fail("Setter failed") })
        })
        assertEquals(1, attempts)
    }

    @Test fun `initialSurfaceConfig build failure propagates without rebinding or retry BitsUT`() {
        val expected = IllegalStateException("build")
        var sets = 0
        var builds = 0
        assertSame(expected, failure {
            initialSurfaceConfig(Any(), isValid = { true }, setSurface = { sets++ },
                build = { builds++; throw expected })
        })
        assertEquals(1, sets)
        assertEquals(1, builds)
    }

    private fun failure(action: () -> Unit): Exception {
        try { action() } catch (e: Exception) { return e }
        throw AssertionError("Expected failure")
    }
}
