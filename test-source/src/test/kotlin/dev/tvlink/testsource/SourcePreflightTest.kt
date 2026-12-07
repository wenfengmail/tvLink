package dev.tvlink.testsource

import org.junit.Assert.*
import org.junit.Test

class SourcePreflightTest {
    private val start = 2_000_000_000L
    private val owner = 7L
    private fun preparing() = SourcePreflight().also { assertTrue(it.start(owner, start, true)) }
    private fun warmed() = preparing().also {
        assertEquals(SourcePreflight.Action.PREPARE, it.frame(owner, start + 1, start + 2, true))
        assertTrue(it.preparedPost(start + 1, start + 3, true))
    }
    private fun armed() = warmed().also {
        assertEquals(SourcePreflight.Action.NONE, it.frame(owner, it.deadlineNs, it.deadlineNs, true))
        assertEquals(SourcePreflight.Phase.ARMED, it.phase)
    }

    @Test fun `fixed 1000ms exact boundary requires subsequent new callback BitsUT`() {
        val run = warmed()
        val deadline = start + 1_000_000_000L
        assertEquals(deadline, run.deadlineNs)
        assertEquals(SourcePreflight.Action.PREPARE, run.frame(owner, deadline - 2, deadline - 1, true))
        assertTrue(run.preparedPost(deadline - 2, deadline - 1, true))
        assertEquals(SourcePreflight.Action.NONE, run.frame(owner, deadline, deadline, true))
        assertFalse(run.beginFormal(owner, deadline, deadline, true))
        // A failed premature begin is terminal, never a retry until a good frame.
        assertEquals(SourcePreflight.Phase.TERMINAL, run.phase)
        val fresh = armed()
        assertEquals(SourcePreflight.Action.NONE, fresh.frame(owner, deadline, deadline + 1, true))
        assertEquals(SourcePreflight.Action.FIRST_FORMAL, fresh.frame(owner, deadline + 16_666_666, deadline + 16_666_667, true))
        assertEquals(-1L, fresh.originNs)
    }

    @Test fun `only actual first formal post establishes full 1800s origin and slot zero BitsUT`() {
        val run = armed()
        val vsync = run.deadlineNs + 16_666_666
        val post = vsync + 700_000
        assertEquals(SourcePreflight.Action.FIRST_FORMAL, run.frame(owner, vsync, vsync + 1, true))
        assertEquals(-1L, run.originNs) // 真实 post 完成之前不提交正式原点。
        assertTrue(run.beginFormal(owner, vsync, post, true))
        assertEquals(vsync, run.originNs)
        val cadence = SourceCadence(run.originNs)
        val posts = SourcePosts()
        assertEquals(0L, cadence.next(vsync))
        assertTrue(posts.accept(0, true, 1920, 1080, true))
        for (i in 1L..107_999L) {
            assertTrue(posts.accept(cadence.next(vsync + i * SourceCadence.SECOND_NS / 60), true, 1920, 1080, true))
        }
        assertEquals(108_000L, posts.valid)
        assertEquals(vsync + 1_800_000_000_000L, cadence.endNs)
        assertEquals(-1L, cadence.next(cadence.endNs))
        assertFalse(run.beginFormal(owner, vsync, post + 1, true))
        assertEquals(vsync, run.originNs)
    }

    @Test fun `unprepared never becomes formal BitsUT`() {
        val run = SourcePreflight()
        assertEquals(SourcePreflight.Action.NONE, run.frame(owner, start, start, true))
        assertFalse(run.beginFormal(owner, start, start, true))
        assertFalse(run.preparedPost(start, start, true))
        assertTrue(run.start(owner, start, true))
        assertEquals(SourcePreflight.Action.STOP, run.frame(owner, run.deadlineNs, run.deadlineNs, true))
        assertEquals(-1L, run.originNs)
    }

    @Test fun `deadline never resets extends or retries after a delayed callback BitsUT`() {
        val run = warmed()
        val deadline = run.deadlineNs
        assertFalse(run.start(owner, start + 900_000_000, true))
        assertEquals(deadline, run.deadlineNs)
        assertEquals(SourcePreflight.Action.PREPARE, run.frame(owner, deadline - 100_000_000, deadline - 99_999_999, true))
        assertTrue(run.preparedPost(deadline - 100_000_000, deadline - 99_999_998, true))
        assertEquals(SourcePreflight.Action.NONE, run.frame(owner, deadline + 200_000_000, deadline + 200_000_001, true))
        assertEquals(deadline, run.deadlineNs)
        assertEquals(2L, run.preparedPosts)
        assertEquals(SourcePreflight.Action.FIRST_FORMAL, run.frame(owner, deadline + 216_666_666, deadline + 216_666_667, true))
        assertEquals(deadline, run.deadlineNs)
    }

    @Test fun `missing owner callbacks cannot resume after watchdog deadline BitsUT`() {
        val run = warmed()
        assertEquals(SourcePreflight.Action.STOP, run.frame(owner, start + 1_000_000_002, start + 1_000_000_002, true))
        assertEquals(SourcePreflight.Phase.TERMINAL, run.phase)
        assertEquals(start + 1_000_000_000, run.deadlineNs)
        assertFalse(run.start(owner, start + 2_000_000_000, true))
        assertEquals(-1L, run.originNs)
    }

    @Test fun `real preparation post at or beyond deadline fails without extension BitsUT`() {
        for (overrun in listOf(0L, 268_377_000L)) {
            val run = warmed()
            val deadline = run.deadlineNs
            assertEquals(SourcePreflight.Action.PREPARE, run.frame(owner, deadline - 20, deadline - 10, true))
            assertFalse(run.preparedPost(deadline - 20, deadline + overrun, true))
            assertEquals(SourcePreflight.Phase.TERMINAL, run.phase)
            assertEquals(deadline, run.deadlineNs)
            assertFalse(run.start(owner, deadline + overrun, true))
            assertEquals(-1L, run.originNs)
        }
    }

    @Test fun `clock reversal and future callback fail terminally BitsUT`() {
        for ((vsync, now) in listOf(start to start + 4, start + 4 to start + 2, start + 10 to start + 9)) {
            val run = warmed()
            assertEquals(SourcePreflight.Action.STOP, run.frame(owner, vsync, now, true))
            assertEquals(SourcePreflight.Phase.TERMINAL, run.phase)
        }
    }

    @Test fun `post clock reversal and wrong callback cannot establish origin BitsUT`() {
        for (invalidPost in listOf(true, false)) {
            val run = armed()
            val vsync = run.deadlineNs + 16_666_666
            assertEquals(SourcePreflight.Action.FIRST_FORMAL, run.frame(owner, vsync, vsync + 10, true))
            assertFalse(run.beginFormal(owner, if (invalidPost) vsync else vsync + 1,
                if (invalidPost) vsync + 9 else vsync + 20, true))
            assertEquals(-1L, run.originNs)
            assertEquals(SourcePreflight.Phase.TERMINAL, run.phase)
        }
    }

    @Test fun `pause surface invalidation owner death mode change and revocation stop all phases BitsUT`() {
        for (make in listOf({ preparing() }, { warmed() }, { armed() })) {
            // All runtime invalidation causes pass the same fresh qualified=false decision.
            repeat(5) {
                val run = make()
                assertEquals(SourcePreflight.Action.STOP, run.frame(owner, run.deadlineNs + 1, run.deadlineNs + 2, false))
                run.terminate()
                assertFalse(run.start(owner, run.deadlineNs + 10, true))
                assertEquals(SourcePreflight.Action.STOP, run.frame(owner, run.deadlineNs + 11, run.deadlineNs + 12, true))
                assertFalse(run.beginFormal(owner, run.deadlineNs + 11, run.deadlineNs + 12, true))
            }
        }
    }

    @Test fun `same identity begins once and foreign identity is rejected BitsUT`() {
        val run = warmed()
        assertFalse(run.start(owner + 1, start + 10, true))
        assertEquals(SourcePreflight.Action.STOP, run.frame(owner + 1, start + 10, start + 11, true))
        val formal = armed()
        val vsync = formal.deadlineNs + 1
        assertEquals(SourcePreflight.Action.FIRST_FORMAL, formal.frame(owner, vsync, vsync + 1, true))
        assertFalse(formal.beginFormal(owner + 1, vsync, vsync + 2, true))
    }

    @Test fun `all terminal phases never revive even before preparation BitsUT`() {
        val run = SourcePreflight()
        run.terminate(); run.terminate()
        assertFalse(run.start(owner, start, true))
        assertEquals(SourcePreflight.Action.STOP, run.frame(owner, start, start, true))
        assertFalse(run.beginFormal(owner, start, start, true))
    }

    @Test fun `duplicate preparation post never increases denominator BitsUT`() {
        val run = warmed()
        assertFalse(run.preparedPost(start + 1, start + 4, true))
        assertEquals(1L, run.preparedPosts)
        assertEquals(SourcePreflight.Phase.TERMINAL, run.phase)
    }

    @Test fun `native dimensions nonzero display and actual60 are mandatory BitsUT`() {
        fun valid(d: Int = 1, w: Int = 1920, h: Int = 1080, hz: Float = 60f,
                  sw: Int = 1920, sh: Int = 1080, vw: Int = 1920, vh: Int = 1080) =
            SourcePreflight.native60(d, w, h, hz, sw, sh, vw, vh)
        assertTrue(valid())
        assertFalse(valid(d = 0)); assertFalse(valid(d = -1))
        assertFalse(valid(w = 1280)); assertFalse(valid(h = 720))
        assertFalse(valid(sw = 1280)); assertFalse(valid(sh = 720))
        assertFalse(valid(vw = 1280)); assertFalse(valid(vh = 720))
        for (hz in listOf(50f, 30f, 120f, Float.NaN, Float.POSITIVE_INFINITY)) assertFalse(valid(hz = hz))
        val run = SourcePreflight()
        assertFalse(run.start(owner, start, valid(d = 0)))
        assertEquals(SourcePreflight.Phase.TERMINAL, run.phase)
    }

    @Test fun `invalid start clock overflow and identity cannot allocate a window BitsUT`() {
        for ((id, now) in listOf(-1L to start, owner to -1L, owner to Long.MAX_VALUE)) {
            val run = SourcePreflight()
            assertFalse(run.start(id, now, true))
            assertEquals(-1L, run.deadlineNs)
            assertEquals(SourcePreflight.Phase.TERMINAL, run.phase)
        }
    }

    @Test fun `formal cadence retains missed slots including first bad interval BitsUT`() {
        val run = armed()
        val vsync = run.deadlineNs + 1
        assertEquals(SourcePreflight.Action.FIRST_FORMAL, run.frame(owner, vsync, vsync + 1, true))
        assertTrue(run.beginFormal(owner, vsync, vsync + 2, true))
        val cadence = SourceCadence(run.originNs)
        assertEquals(0L, cadence.next(run.originNs))
        assertEquals(16L, cadence.next(run.originNs + 268_377_000))
        assertEquals(-1L, cadence.next(run.originNs + 16_666_666))
        assertEquals(run.originNs + 1_800_000_000_000L, cadence.endNs)
    }
    @Test fun `late first actual post preserves vsync slot zero and exposes lateness BitsUT`() {
        val run = armed()
        val vsync = run.deadlineNs + 16_666_666
        val post = vsync + 268_377_000
        assertEquals(SourcePreflight.Action.FIRST_FORMAL, run.frame(owner, vsync, vsync + 1, true))
        assertEquals(-1L, run.originNs)
        assertTrue(run.beginFormal(owner, vsync, post, true))
        assertEquals(vsync, run.originNs)
        val clock = SourceCadence(run.originNs)
        assertEquals(0L, clock.next(vsync))
        assertEquals(16L, clock.next(post)) // 晚 post 不改写 vsync，也不补齐遗漏槽。
        assertEquals(268_377_000L, post - run.originNs)
        assertEquals(vsync + 1_800_000_000_000L, clock.endNs)
    }

    @Test fun `invalid qualification after real post never commits formal origin BitsUT`() {
        val run = armed()
        val vsync = run.deadlineNs + 16_666_666
        assertEquals(SourcePreflight.Action.FIRST_FORMAL, run.frame(owner, vsync, vsync + 1, true))
        assertFalse(run.beginFormal(owner, vsync, vsync + 700_000, false))
        assertEquals(-1L, run.originNs)
        assertEquals(SourcePreflight.Phase.TERMINAL, run.phase)
    }

}
