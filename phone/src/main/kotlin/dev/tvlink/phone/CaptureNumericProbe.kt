package dev.tvlink.phone

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.SystemClock
import dev.tvlink.timing.NumericJournal
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Native-source only, numeric files only. No pixels, CSD, socket addresses or credentials. */
internal class CaptureNumericProbe(files: File, request: Long) : Closeable {
    internal val directory = File(files, "capture60/run-${UUID.randomUUID()}").apply { check(mkdirs()) }
    internal val start = System.nanoTime()
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "tvlink-capture-bound").apply { isDaemon = true } }
    @Volatile private var ended = false
    private val journal = NumericJournal(60, 32_000, capacity = 2048, onFailure = {
        runCatching { File(directory, "writer-failure.txt").writeText(it.javaClass.simpleName) }
    }) { File(directory, "encoder.v1.bin").outputStream() }
    private val metadata = JSONObject().put("schema", 1).put("request", request).put("start_ns", start)
        .put("window_ns", 60_000_000_000L).put("clock", "phone_System.nanoTime_ns_PTS_us")
        .put("evidence", "encoder_output_not_capture_latch_or_panel")

    init {
        journal.record(1, start, request, -1, SystemClock.elapsedRealtimeNanos())
        save()
        timer.schedule({ close() }, 60, TimeUnit.SECONDS)
    }

    fun row(kind: Long, ns: Long, frame: Long = 0, pts: Long = -1, a: Long = 0, b: Long = 0, c: Long = 0, d: Long = 0) {
        if (!ended && ns - start < 60_000_000_000L) journal.record(kind, ns, frame, pts, a, b, c, d)
    }

    @Synchronized fun boundary(times: LongArray) {
        metadata.put("source_boundary_v2", org.json.JSONArray(times.toList()))
        save()
    }

    @Synchronized fun codec(codec: MediaCodec, requested: MediaFormat) {
        runCatching {
        val caps = codec.codecInfo.getCapabilitiesForType("video/avc")
        val video = checkNotNull(caps.videoCapabilities)
        metadata.put("codec", codec.name)
            .put("requested", numericFormat(requested))
            .put("configured_input", numericFormat(codec.inputFormat))
            .put("configured_output", numericFormat(codec.outputFormat))
            .put("claims_size_rate", video.areSizeAndRateSupported(1920, 1080, 60.0))
            .put("rate_range_1080", video.getSupportedFrameRatesFor(1920, 1080).toString())
            .put("bitrate_range", video.bitrateRange.toString())
            .put("profile_levels", org.json.JSONArray(caps.profileLevels.map { "${it.profile}:${it.level}" }))
            .put("surface_color", caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface))
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            metadata.put("low_latency_feature_claim", caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency))
        }
        }.onFailure { metadata.put("codec_query_failure", it.javaClass.simpleName) }
        save()
    }

    @Synchronized fun output(format: MediaFormat) { metadata.put("actual_output", numericFormat(format)); save() }

    @Synchronized fun recovery(detail: String) {
        if (!ended) runCatching { File(directory, "recovery.txt").appendText("${System.nanoTime()} $detail\n") }
            .onFailure { metadata.put("recovery_write_failure", it.javaClass.simpleName); save() }
    }

    private fun numericFormat(format: MediaFormat): JSONObject = JSONObject().apply {
        for (key in listOf("width", "height", "frame-rate", "bitrate", "i-frame-interval", "color-format",
            "profile", "level", "latency", "low-latency", "max-fps-to-encoder", "operating-rate", "priority",
            "repeat-previous-frame-after", "max-bframes", "crop-left", "crop-top", "crop-right", "crop-bottom")) {
            put(key, if (format.containsKey(key)) runCatching { format.getNumber(key) }.getOrNull() ?: "non_numeric" else "absent")
        }
    }
    private fun save() {
        runCatching { File(directory, "metadata.json").writeText(metadata.toString(2) + "\n") }
            .onFailure { metadata.put("metadata_write_failure", it.javaClass.simpleName) }
    }

    @Synchronized override fun close() {
        if (ended) return
        ended = true
        val end = System.nanoTime()
        journal.finish(end)
        metadata.put("end_ns", end).put("writer_closed", runCatching { journal.awaitWriter(1000) }.getOrDefault(false))
        save()
        timer.shutdown()
    }
}
