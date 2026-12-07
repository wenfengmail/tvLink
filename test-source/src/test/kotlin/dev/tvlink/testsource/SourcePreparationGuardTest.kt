package dev.tvlink.testsource

import org.junit.Assert.*
import org.junit.Test

class SourcePreparationGuardTest {
    private val start = 2_000_000_000L
    private val deadline = start + SourcePreflight.PREPARATION_NS
    private val budget = SourcePreparationGuard.FRAME_BUDGET_NS
    private fun decision(remaining: Long, posts: Long = 1) = SourcePreparationGuard.decide(
        start, deadline, deadline - remaining, deadline - remaining, posts, true)

    @Test fun `remaining zero skips BitsUT`() { assertEquals(SourcePreparationGuard.Decision.SKIP, decision(0)) }
    @Test fun `remaining one skips BitsUT`() { assertEquals(SourcePreparationGuard.Decision.SKIP, decision(1)) }
    @Test fun `remaining budget minus one skips BitsUT`() { assertEquals(SourcePreparationGuard.Decision.SKIP, decision(budget - 1)) }
    @Test fun `remaining budget skips BitsUT`() { assertEquals(SourcePreparationGuard.Decision.SKIP, decision(budget)) }
    @Test fun `remaining budget plus one draws BitsUT`() { assertEquals(SourcePreparationGuard.Decision.DRAW, decision(budget + 1)) }
    @Test fun `unprepared cannot skip successfully BitsUT`() {
        assertEquals(SourcePreparationGuard.Decision.DRAW, decision(budget + 1, 0))
        for (remaining in listOf(0L, 1L, budget)) assertEquals(SourcePreparationGuard.Decision.STOP, decision(remaining, 0))
    }
    @Test fun `invalid inputs and regressing time stop BitsUT`() {
        assertEquals(SourcePreparationGuard.Decision.STOP, SourcePreparationGuard.decide(start, deadline, start + 2, start + 1, 1, true))
        assertEquals(SourcePreparationGuard.Decision.STOP, SourcePreparationGuard.decide(start, deadline, start - 1, start, 1, true))
        assertEquals(SourcePreparationGuard.Decision.STOP, SourcePreparationGuard.decide(start, deadline, start, start, 1, false))
        assertEquals(SourcePreparationGuard.Decision.STOP, SourcePreparationGuard.decide(start, deadline, start, start, -1, true))
        assertEquals(SourcePreparationGuard.Decision.STOP, SourcePreparationGuard.decide(-1, deadline, start, start, 1, true))
        assertEquals(SourcePreparationGuard.Decision.STOP, SourcePreparationGuard.decide(Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE, 1, true))
    }
    @Test fun `deadline cannot extend or reset BitsUT`() {
        for (changed in listOf(deadline - 1, deadline + 1)) {
            assertEquals(SourcePreparationGuard.Decision.STOP, SourcePreparationGuard.decide(start, changed, start, start, 1, true))
        }
    }
    @Test fun `clock advances past deadline before draw skip preserves state BitsUT`() {
        assertEquals(SourcePreparationGuard.Decision.SKIP, SourcePreparationGuard.decide(start, deadline, deadline - 1, deadline + 1, 1, true))
    }
    @Test fun `skip does not prepare or arm and subsequent real callback posts formal origin BitsUT`() {
        val run = SourcePreflight()
        assertTrue(run.start(7, start, true))
        assertEquals(SourcePreflight.Action.PREPARE, run.frame(7, start + 1, start + 2, true))
        assertTrue(run.preparedPost(start + 1, start + 3, true))
        val near = deadline - budget
        assertEquals(SourcePreflight.Action.PREPARE, run.frame(7, near, near, true))
        assertEquals(SourcePreparationGuard.Decision.SKIP, SourcePreparationGuard.decide(run.startNs, run.deadlineNs, near, near, run.preparedPosts, true))
        assertEquals(1L, run.preparedPosts)
        assertEquals(SourcePreflight.Phase.PREPARING, run.phase)
        assertEquals(deadline, run.deadlineNs)
        assertEquals(-1L, run.originNs)
        assertEquals(SourcePreflight.Action.NONE, run.frame(7, deadline, deadline, true))
        assertEquals(SourcePreflight.Phase.ARMED, run.phase)
        val vsync = deadline + budget
        assertEquals(SourcePreflight.Action.FIRST_FORMAL, run.frame(7, vsync, vsync + 1, true))
        assertEquals(-1L, run.originNs)
        assertTrue(run.beginFormal(7, vsync, vsync + 700_000, true))
        assertEquals(vsync, run.originNs)
        assertEquals(1L, run.preparedPosts)
        val clock = SourceCadence(vsync)
        assertEquals(0L, clock.next(vsync))
        assertEquals(vsync + 1800 * SourceCadence.SECOND_NS, clock.endNs)
    }
}
