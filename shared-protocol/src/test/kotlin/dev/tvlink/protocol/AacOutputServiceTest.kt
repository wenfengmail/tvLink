package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test

/** Pure scheduling and age contracts; callbacks are not a real MediaCodec or AudioTrack. */
class AacOutputServiceTest {
    @Test fun ownerJoinsAndFooterShareOneTotalTwoSecondBudget() {
        var now = 100L
        val budget = AacOwnerCleanupBudget(5000) { now }
        assertEquals(2000L, budget.remainingMs())
        now += 1_500_000_000
        assertEquals(500L, budget.remainingMs())
        now += 499_500_000
        assertEquals(0L, budget.remainingMs())
        now += 500_000
        assertEquals(0L, budget.remainingMs())
        now += 10_000_000
        assertEquals(0L, budget.remainingMs())
        assertThrows(IllegalArgumentException::class.java) { AacOwnerCleanupBudget(0) { now } }
        assertThrows(IllegalArgumentException::class.java) { AacOwnerCleanupBudget(-1) { now } }
    }
    @Test fun shorterOwnerBudgetCannotBeExtendedByAnotherWait() {
        var now=0L
        val budget=AacOwnerCleanupBudget(100) { now }
        now=60_000_000
        assertEquals(40L, budget.remainingMs())
        now=100_000_000
        assertEquals(0L, budget.remainingMs())
    }
    @Test fun readyAgedOutputIsServicedBeforeAgeCheck() {
        val receipts = arrayListOf(0L)
        var releases = 0; var writes = 0; var discards = 0
        val now = 88_052_000L
        val calls = AacOutputService.service({ true }, {
            if (receipts.isEmpty()) false else {
                val receipt = receipts.removeAt(0)
                try { if(AacOutputService.fresh(receipt, now)) writes++ else discards++ }
                finally { releases++ }
                true
            }
        }, { check(receipts.all { AacOutputService.fresh(it, now) }) })
        assertEquals(2, calls); assertEquals(1, releases); assertEquals(1, discards); assertEquals(0, writes)
    }
    @Test fun nullOutputStillFailsAgeWithoutInventedRelease() {
        var releases = 0
        assertThrows(IllegalStateException::class.java) {
            AacOutputService.service({ true }, { false }, {
                check(AacOutputService.fresh(0, 80_000_000))
                releases++
            })
        }
        assertEquals(0, releases)
    }
    @Test fun nullThenLateReadyIsDiscardedWithoutRelaxingDeadline() {
        var ready = false; var calls = 0; var discards = 0
        val drain = { calls++; if(ready) { assertFalse(AacOutputService.fresh(0, 88_052_000)); discards++; ready=false; true } else false }
        AacOutputService.service({ true }, drain, {})
        ready=true
        AacOutputService.service({ true }, drain, {})
        assertEquals(3, calls); assertEquals(1, discards)
    }
    @Test fun cancellationDuringLeaseReleasesAndSkipsAgeAndFurtherDrain() {
        var current = true; var releases = 0; var ageChecks = 0
        val calls = AacOutputService.service({ current }, {
            try { current=false; assertTrue(AacOutputService.fresh(0, 1)); true }
            finally { releases++ }
        }, { ageChecks++ })
        assertEquals(1, calls); assertEquals(1, releases); assertEquals(0, ageChecks)
    }
    @Test fun formatAndThreeSlotsBoundServiceEvenWhenAlwaysReady() {
        var drains=0; var ageChecks=0
        assertEquals(4, AacOutputService.service({ true }, { drains++; true }, { ageChecks++ }))
        assertEquals(4, drains); assertEquals(1, ageChecks); assertEquals(3, AacFormat.QUEUE_SLOTS)
    }
    @Test fun exactEightyMsAndReversedClockCannotWrite() {
        assertTrue(AacOutputService.fresh(10, 80_000_009))
        assertFalse(AacOutputService.fresh(10, 80_000_010))
        assertFalse(AacOutputService.fresh(10, 9))
        assertEquals(-1L, AacOutputService.oldestAge(emptyList(), 100))
        assertEquals(90L, AacOutputService.oldestAge(listOf(20,10,30), 100))
    }
    @Test fun cancelledServiceDoesNotAcquireOrCheckAnything() {
        assertEquals(0, AacOutputService.service({ false }, { error("acquired") }, { error("age") }))
    }
    @Test fun outputExceptionReleasesLeaseAndDoesNotContinue() {
        var released=0; var calls=0
        assertThrows(IllegalStateException::class.java) {
            AacOutputService.service({ true }, { calls++; try { error("output") } finally { released++ } }, {})
        }
        assertEquals(1, released); assertEquals(1, calls)
    }
}
