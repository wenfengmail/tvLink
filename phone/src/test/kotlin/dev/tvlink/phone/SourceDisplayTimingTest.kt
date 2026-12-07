package dev.tvlink.phone

import org.junit.Assert.*
import org.junit.Test

/** Pure fixtures prove mapping and rejection only, never vendor fields or live rendering. */
class SourceDisplayTimingTest {
    class Mode {
        fun getPhysicalWidth() = 1920
        fun getPhysicalHeight() = 1080
    }
    open class Info {
        @JvmField var displayId = 8
        @JvmField var modeId = 2
        @JvmField var defaultModeId = 1
        @JvmField var renderFrameRate = 30f
        @JvmField var refreshRateOverride = 0f
        @JvmField var appVsyncOffsetNanos = 123456789L
        @JvmField var presentationDeadlineNanos = 987654321L
        fun getMode() = Mode()
        open fun getRefreshRate() = if (refreshRateOverride > 0) refreshRateOverride else renderFrameRate
    }
    class Override(@JvmField val uid: Int, @JvmField val frameRateHz: Float)
    class VendorInfo : Info() {
        @JvmField val frameRateOverrides = arrayOf(Override(99999, 17f), Override(10001, 30f), Override(10002, 60f))
    }
    private fun wire(info: Any? = Info()) = SourceDisplayTiming.read(info, 500L, 10001, 10002)
    private fun parsed(info: Any? = Info()) = checkNotNull(SourceDisplayTiming.parse(wire(info)))

    @Test fun `mode and scheduled render rate remain independent`() {
        val s = parsed()
        assertEquals(8L, s.values.getValue("displayId").number)
        assertEquals(2L, s.values.getValue("modeId").number)
        assertEquals(1L, s.values.getValue("defaultModeId").number)
        assertEquals(1920L, s.values.getValue("nativeWidth").number)
        assertEquals(1080L, s.values.getValue("nativeHeight").number)
        assertEquals(30f, s.values.getValue("renderFrameRate").number)
        assertEquals(500L, s.ns)
    }
    @Test fun `getter override and render preserve different actual numbers`() {
        val s = parsed(Info().apply { refreshRateOverride = 24f; renderFrameRate = 60f })
        assertEquals(24f, s.values.getValue("getRefreshRate").number)
        assertEquals(60f, s.values.getValue("renderFrameRate").number)
        assertEquals(24f, s.values.getValue("refreshRateOverride").number)
    }
    @Test fun `zero override is measured zero not missing`() {
        val v = parsed().values.getValue("refreshRateOverride")
        assertEquals(SourceDisplayTiming.MEASURED, v.state); assertEquals(0f, v.number)
    }
    @Test fun `nanosecond phase and deadline preserve integer units`() {
        val s = parsed()
        assertEquals(123456789L, s.values.getValue("appVsyncOffsetNanos").number)
        assertEquals(987654321L, s.values.getValue("presentationDeadlineNanos").number)
    }
    @Test fun `missing render field remains absent never thirty`() {
        val s = parsed(Any())
        assertEquals(SourceDisplayTiming.ABSENT, s.values.getValue("renderFrameRate").state)
        assertNull(s.values.getValue("renderFrameRate").number)
    }
    @Test fun `null or denied object is unknown not absent`() {
        val s = parsed(null)
        assertEquals(SourceDisplayTiming.UNKNOWN, s.status)
        assertTrue(s.values.values.all { it.state == SourceDisplayTiming.UNKNOWN && it.number == null })
    }
    @Test fun `throwing accessor stays unknown without exception content`() {
        val s = parsed(object : Info() { override fun getRefreshRate(): Float = throw SecurityException("private") })
        assertEquals(SourceDisplayTiming.UNKNOWN, s.values.getValue("getRefreshRate").state)
        assertNull(s.values.getValue("getRefreshRate").number)
    }
    @Test fun `uid overrides copy only source and phone`() {
        val s = parsed(VendorInfo())
        assertEquals(30f, s.values.getValue("sourceUidRateOverride").number)
        assertEquals(60f, s.values.getValue("phoneUidRateOverride").number)
        assertEquals(12, s.values.size)
        assertEquals(SourceDisplayTiming.ABSENT, parsed().values.getValue("sourceUidRateOverride").state)
    }
    @Test fun `missing own uid entry is unknown`() {
        val s = checkNotNull(SourceDisplayTiming.parse(SourceDisplayTiming.read(VendorInfo(), 500, 10003, 10004)))
        assertEquals(SourceDisplayTiming.UNKNOWN, s.values.getValue("sourceUidRateOverride").state)
        assertNull(s.values.getValue("phoneUidRateOverride").number)
    }
    @Test fun `malformed version size state and nonfinite floats rejected`() {
        assertNull(SourceDisplayTiming.parse(longArrayOf()))
        for ((index, bad) in listOf(0 to 99L, 1 to 0L, 2 to -1L, 3 to -1L, 5 to 4L,
            18 to Float.NaN.toRawBits().toLong(), 18 to Float.POSITIVE_INFINITY.toRawBits().toLong(),
            18 to (-30f).toRawBits().toLong(), 18 to Long.MAX_VALUE)) {
            val w = wire(); w[index] = bad
            assertNull("index=$index bad=$bad", SourceDisplayTiming.parse(w))
        }
        val absentPayload = wire(Any()); absentPayload[6] = 30L
        assertNull(SourceDisplayTiming.parse(absentPayload))
        val fakeKnown = wire(); fakeKnown[1] = SourceDisplayTiming.UNKNOWN
        assertNull(SourceDisplayTiming.parse(fakeKnown))
    }
}
