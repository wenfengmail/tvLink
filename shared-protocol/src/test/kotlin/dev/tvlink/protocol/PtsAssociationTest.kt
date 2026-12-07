package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test

class PtsAssociationTest {
    private fun frame(n: Long) = AacSourceFrames.Frame(n, 480 + n * 1024, 700 + n, byteArrayOf(1, 2))
    private fun add(p: PtsAssociation, n: Long) { p.add(PtsAssociation.floorPts(n), frame(n)) }
    @Test fun `legal rounded one microsecond output retains real source gap and receipt`() {
        val p = PtsAssociation(); add(p, 2)
        assertEquals(42666L, PtsAssociation.floorPts(2)); assertEquals(42667L, PtsAssociation.roundPts(2))
        val result = checkNotNull(p.take(42667))
        assertEquals(2528L, result.sourceSample); assertEquals(702L, result.receiptNs); assertEquals(2L, result.ordinal)
        assertEquals(0, result.pcm.size); assertEquals(0, p.size)
    }
    @Test fun `measured minus one microsecond returns submitted source metadata`() {
        val p = PtsAssociation()
        for (n in 0L..2L) { add(p, n); assertEquals(n, p.take(PtsAssociation.floorPts(n))?.ordinal) }
        val submitted = AacSourceFrames.Frame(3, 4512, 95070487914200, byteArrayOf(1, 2))
        p.add(64000, submitted)
        assertEquals(listOf(64000L), p.keys)
        val result = checkNotNull(p.take(63999))
        assertEquals(3L, result.ordinal); assertEquals(4512L, result.sourceSample)
        assertEquals(95070487914200L, result.receiptNs); assertEquals(0, result.pcm.size)
        assertEquals(0, p.size); assertNull(p.take(63999)); assertNull(p.take(64000))
    }
    @Test fun `both one microsecond boundaries retain source and reject two`() {
        for (delta in listOf(-1L, 1L)) {
            val p = PtsAssociation(); add(p, 1)
            assertNull(p.take(21331)); assertNull(p.take(21335)); assertEquals(1, p.size)
            val result = checkNotNull(p.take(21333 + delta))
            assertEquals(1L, result.ordinal); assertEquals(1504L, result.sourceSample); assertEquals(701L, result.receiptNs)
        }
    }
    @Test fun `negative input and clear cannot reset replay boundaries`() {
        val p = PtsAssociation()
        assertThrows(IllegalArgumentException::class.java) { p.add(-1, frame(0)) }
        add(p, 0); assertNull(p.take(-1)); assertEquals(0L, p.take(1)?.ordinal)
        p.clear(); assertThrows(IllegalArgumentException::class.java) { add(p, 0) }
        add(p, 1); assertNull(p.take(1)); assertEquals(1, p.size)
    }
    @Test fun `exact floor output remains unchanged`() {
        val p = PtsAssociation(); add(p, 1); assertEquals(1L, p.take(21333)?.ordinal)
    }
    @Test fun `large offset negative priming and arbitrary one microsecond reject without consuming`() {
        val p = PtsAssociation(); add(p, 1)
        for (pts in listOf(-1L, 0L, 21331L, 21335L, Long.MIN_VALUE, Long.MAX_VALUE, 100000L)) assertNull(p.take(pts))
        assertEquals(1, p.size); assertEquals(1L, p.take(21333)?.ordinal)
    }
    @Test fun `replay and reversed outputs cannot relabel another pending frame`() {
        val p = PtsAssociation(); add(p, 1); add(p, 2)
        assertEquals(2L, p.take(42666)?.ordinal)
        assertNull(p.take(42666)); assertNull(p.take(21333)); assertEquals(1, p.size)
        assertThrows(IllegalArgumentException::class.java) { add(p, 1) }
    }
    @Test fun `duplicate ambiguous input unknown key and fourth slot reject`() {
        val p = PtsAssociation(); add(p, 0)
        assertThrows(IllegalArgumentException::class.java) { add(p, 0) }
        assertThrows(IllegalArgumentException::class.java) { p.add(1, frame(1)) }
        add(p, 1); add(p, 2)
        assertThrows(IllegalArgumentException::class.java) { add(p, 3) }
        assertNull(p.take(2)); assertEquals(3, p.size)
        p.clear(); assertEquals(0, p.size)
    }
    @Test fun `unknown priming offset never selects FIFO head`() {
        val p = PtsAssociation(); add(p, 10); add(p, 11); add(p, 12)
        assertNull(p.take(9000)); assertEquals(3, p.size)
        assertEquals(PtsAssociation.floorPts(10), p.nearest(9000))
    }
}
