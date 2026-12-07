package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test

class AacInputAdmissionTest {
    private class Owner {
        var now = 1_000_000L
        var current = true
        val queue = AacTimedQueue { now }
        val pending = linkedMapOf(0L to now, 1L to now, 2L to now)
        var claims = 0
        var inputs = 0
        fun tick(): AacInputAdmission.Decision {
            check(AacInputAdmission.pendingFresh(pending.values, now)) { "UNSUPPORTED_AAC_DECODER_AGE" }
            val decision = AacInputAdmission.decide(pending.size, current)
            if (decision == AacInputAdmission.Decision.CLAIM) {
                val claim = queue.claim()
                if (claim != null) {
                    claims++
                    try {
                        inputs++
                        pending[claim.au.sampleIndex] = claim.enqueuedNs
                    } finally { queue.release(claim) }
                }
            }
            return decision
        }
        fun offer() = queue.offer(AacFormat.Au(3, 3072, 100, byteArrayOf(1, 2, 3)))
    }

    @Test fun `full slots wait without claim input or unsupported`() {
        val owner = Owner(); assertTrue(owner.offer())
        repeat(10) {
            assertEquals(AacInputAdmission.Decision.WAIT, owner.tick())
            owner.now += 2_000_000L
        }
        assertEquals(0, owner.claims); assertEquals(0, owner.inputs)
        val untouched = owner.queue.claim()!!
        assertEquals(1_000_000L, untouched.enqueuedNs)
        assertArrayEquals(byteArrayOf(1, 2, 3), untouched.au.payload)
        owner.queue.release(untouched); owner.queue.close()
    }

    @Test fun `actual output slot removal admits once and preserves original receipt`() {
        val owner = Owner(); assertTrue(owner.offer())
        assertEquals(AacInputAdmission.Decision.WAIT, owner.tick())
        owner.now += 20_000_000L
        owner.pending.remove(0L)
        assertEquals(AacInputAdmission.Decision.CLAIM, owner.tick())
        assertEquals(1, owner.claims); assertEquals(1, owner.inputs)
        assertEquals(1_000_000L, owner.pending[3072L])
        assertEquals(AacInputAdmission.Decision.WAIT, owner.tick())
        owner.pending.remove(1L)
        owner.tick()
        assertEquals(1, owner.inputs); assertNull(owner.queue.claim()); owner.queue.close()
    }

    @Test fun `full not ready fails at original eighty ms instead of capacity`() {
        val owner = Owner(); assertTrue(owner.offer())
        owner.now += AudioPcm.MAX_AGE_NS - 1
        assertEquals(AacInputAdmission.Decision.WAIT, owner.tick())
        owner.now++
        val failure = assertThrows(IllegalStateException::class.java) { owner.tick() }
        assertEquals("UNSUPPORTED_AAC_DECODER_AGE", failure.message)
        assertEquals(0, owner.claims); assertEquals(0, owner.inputs); owner.queue.close()
    }

    @Test fun `cancel with free or full capacity never claims`() {
        for (count in 0..3) {
            val owner = Owner(); assertTrue(owner.offer())
            while (owner.pending.size > count) owner.pending.remove(owner.pending.keys.first())
            owner.current = false
            assertEquals(AacInputAdmission.Decision.CANCEL, owner.tick())
            assertEquals(0, owner.claims); assertEquals(0, owner.inputs); owner.queue.close()
        }
    }

    @Test fun `every pending receipt keeps exact age boundary and reverse clock rejects`() {
        assertTrue(AacInputAdmission.pendingFresh(emptyList(), 0))
        assertTrue(AacInputAdmission.pendingFresh(listOf(0, 1), AudioPcm.MAX_AGE_NS - 1))
        assertFalse(AacInputAdmission.pendingFresh(listOf(0, 1), AudioPcm.MAX_AGE_NS))
        assertFalse(AacInputAdmission.pendingFresh(listOf(101), 100))
        assertTrue(AacInputAdmission.pendingFresh(listOf(Long.MAX_VALUE - 1), Long.MAX_VALUE))
    }

    @Test fun `all original capacities and invalid counts are explicit`() {
        for (count in 0..2) assertEquals(AacInputAdmission.Decision.CLAIM, AacInputAdmission.decide(count, true))
        assertEquals(AacInputAdmission.Decision.WAIT, AacInputAdmission.decide(3, true))
        for (count in listOf(-1, 4)) assertThrows(IllegalArgumentException::class.java) { AacInputAdmission.decide(count, true) }
    }
}
