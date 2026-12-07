package dev.tvlink.receiver

import org.junit.Assert.*
import org.junit.Test

class DecoderLowLatencyTest {
    private fun projectRoot(): java.io.File {
        var directory = java.io.File(System.getProperty("user.dir")).absoluteFile
        while (!java.io.File(directory, "settings.gradle.kts").isFile) directory = checkNotNull(directory.parentFile)
        return directory
    }

    @Test fun `exact codec on API28 adds only one vendor key BitsUT`() {
        assertEquals(mapOf("vendor.low-latency.enable" to 1),
            DecoderLowLatency.parameters("OMX.amlogic.avc.decoder.awesome", 28))
    }

    @Test fun `older and newer platforms remain unchanged BitsUT`() {
        for (api in listOf(0, 25, 26, 27, 29, 30, 36))
            assertTrue(DecoderLowLatency.parameters(DecoderLowLatency.CODEC, api).isEmpty())
    }

    @Test fun `foreign and similar codec names remain unchanged BitsUT`() {
        for (codec in listOf("", "OMX.google.h264.decoder", "c2.amlogic.avc.decoder",
            "OMX.amlogic.avc.decoder", DecoderLowLatency.CODEC.uppercase(), DecoderLowLatency.CODEC + " "))
            assertTrue(DecoderLowLatency.parameters(codec, 28).isEmpty())
    }

    @Test fun `format echo records numeric values without claiming support BitsUT`() {
        val values = mapOf(DecoderLowLatency.KEY to 1, "low-latency" to 0, "width" to 1920, "height" to 1080)
        val calls = mutableListOf<String>()
        val report = DecoderLowLatency.observe { { key -> calls.add(key); values[key] } }
        assertEquals(listOf(DecoderLowLatency.KEY, "low-latency", "width", "height"), calls)
        assertTrue(report.contains("vendor(present=1 value=1 readable=1)"))
        assertTrue(report.contains("lowLatency(present=1 value=0 readable=1)"))
        assertTrue(report.contains("width(present=1 value=1920 readable=1)"))
        assertTrue(report.contains("height(present=1 value=1080 readable=1)"))
        assertTrue(report.contains("supportVerified=0 benefitVerified=0"))
    }

    @Test fun `missing keys preserve absence without assuming unsupported BitsUT`() {
        val report = DecoderLowLatency.observe { { null } }
        assertTrue(report.contains("inputFormatReported=1"))
        assertTrue(report.contains("vendor(present=0 value=0 readable=1)"))
        assertTrue(report.contains("supportVerified=0"))
    }

    @Test fun `unavailable input format is reported without diagnostic failure BitsUT`() {
        val report = DecoderLowLatency.observe { throw IllegalStateException("not available") }
        assertTrue(report.contains("configureSucceeded=1 inputFormatReported=0"))
        assertTrue(report.contains("vendor(present=-1 value=0 readable=0)"))
    }

    @Test fun `unreadable key does not discard other actual dimensions BitsUT`() {
        val report = DecoderLowLatency.observe { { key ->
            if (key == DecoderLowLatency.KEY) throw ClassCastException("not integer")
            if (key == "width") 1920 else null
        } }
        assertTrue(report.contains("vendor(present=-1 value=0 readable=0)"))
        assertTrue(report.contains("width(present=1 value=1920 readable=1)"))
    }

    @Test fun `configure failure path and callback scheduling remain byte identical BitsUT`() {
        val path = "tv-receiver/src/main/kotlin/dev/tvlink/receiver/AsyncDecoder.kt"
        val root = projectRoot()
        val before = checkNotNull(javaClass.getResourceAsStream("/decoder-baseline/TV-LOWLATENCY-001.kt.txt")).bufferedReader().use { it.readText() }
        val candidate = java.io.File(root, path).readText()
        // Exclude the offline helper; runtime must satisfy the original invariant without normalization.
        val after = candidate.substringBefore("\n/** Offline policy helper only;")
        val begin = after.indexOf("                if (DecoderLowLatency.parameters(")
        val end = after.indexOf("                d.setOnFrameRenderedListener", begin)
        assertTrue(begin > after.indexOf("                d.configure(format, surface, null, 0)"))
        assertEquals(before, after.removeRange(begin, end))
        assertTrue(after.contains("catch (e: Exception) { failure.set(e) } finally { done.countDown() }"))
        assertTrue(after.contains("failure.get()?.let { throw it }"))
    }
}
