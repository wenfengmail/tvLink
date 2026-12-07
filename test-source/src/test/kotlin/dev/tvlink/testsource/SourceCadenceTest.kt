package dev.tvlink.testsource

import org.junit.Assert.*
import org.junit.Test

class SourceCadenceTest {
    @Test fun `exact 60Hz enumerates full 30 minutes without drift BitsUT`() {
        val origin = 7_500_000_000L
        val cadence = SourceCadence(origin)
        assertEquals(origin + 1_800_000_000_000L, cadence.endNs)
        repeat(108_000) { i ->
            val frameTime = origin + i * SourceCadence.SECOND_NS / 60
            assertEquals(i.toLong(), cadence.next(frameTime))
        }
        assertEquals(-1L, cadence.next(cadence.endNs))
    }

    @Test fun `120Hz duplicate callbacks do not add posts and 50Hz does not fake 60 BitsUT`() {
        val fast = SourceCadence(0, 1)
        val fastIds = (0L until 120).map { fast.next(it * SourceCadence.SECOND_NS / 120) }.filter { it >= 0 }
        assertEquals((0L..59L).toList(), fastIds)
        val slow = SourceCadence(0, 1)
        val slowIds = (0L until 50).map { slow.next(it * SourceCadence.SECOND_NS / 50) }
        assertEquals(listOf(0L, 1L, 2L, 4L, 5L, 6L), slowIds.take(6))
        assertEquals(59L, slowIds.last())
        assertEquals(10, ((0L..59L).toSet() - slowIds.toSet()).size)
    }

    @Test fun `late and regressing vsyncs neither backfill nor create boundary slots BitsUT`() {
        val cadence = SourceCadence(900, 1)
        assertEquals(-1L, cadence.next(899))
        assertEquals(0L, cadence.next(900))
        assertEquals(-1L, cadence.next(900))
        assertEquals(4L, cadence.next(900 + 66_666_666L))
        assertEquals(-1L, cadence.next(900 + 16_666_666L))
        assertEquals(-1L, cadence.next(cadence.endNs - 1))
        assertEquals(-1L, cadence.next(cadence.endNs + 1))
    }
}
