package dev.tvlink.testsource

import org.junit.Assert.*
import org.junit.Test

class SourceLifecycleTest {
    @Test fun `resume and surface are both required in either order BitsUT`() {
        for (surfaceFirst in listOf(true, false)) {
            val run = SourceLifecycle()
            if (surfaceFirst) run.surfaceCreated() else run.resume()
            assertFalse(run.start())
            if (surfaceFirst) run.resume() else run.surfaceCreated()
            assertTrue(run.start())
            assertFalse(run.start())
        }
    }
    @Test fun `pause partial run cannot resume or replace destroyed surface BitsUT`() {
        val run = SourceLifecycle()
        run.resume(); run.surfaceCreated(); assertTrue(run.start())
        assertTrue(run.terminate(2))
        run.resume(); run.surfaceCreated()
        assertFalse(run.start()); assertFalse(run.resumed)
        assertEquals(2, run.reason)
        assertFalse(run.terminate(3)); assertEquals(2, run.reason)
    }
    @Test fun `all actual stop causes are terminal including before first post BitsUT`() {
        for (reason in 1..7) {
            val run = SourceLifecycle()
            assertTrue(run.terminate(reason))
            run.resume(); run.surfaceCreated()
            assertFalse(run.start()); assertFalse(run.surface)
            assertEquals(reason, run.reason)
            val fresh = SourceLifecycle()
            fresh.resume(); fresh.surfaceCreated(); assertTrue(fresh.start())
        }
    }
}
