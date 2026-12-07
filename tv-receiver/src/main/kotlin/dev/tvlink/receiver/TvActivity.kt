package dev.tvlink.receiver

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.ViewModelProvider
import dev.tvlink.diagnostics.*
import dev.tvlink.protocol.CodecProgress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class TvActivity : ComponentActivity(), SurfaceHolder.Callback {
    private lateinit var log: DiagnosticLog
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var currentSurface: AtomicBoolean? = null
    private var surfaceTiming: ReceiverTiming? = null
    private var destroyed = false

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        log = ViewModelProvider(this)[DiagnosticLog::class.java]
        val mode = windowManager.defaultDisplay.mode
        log.append("tv api=${Build.VERSION.SDK_INT} displayMode=${mode.physicalWidth}x${mode.physicalHeight}@${mode.refreshRate}")
        log.append("Local 1080p60 AVC fixture only; no LAN, no HDMI presentation measurement")
        setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().padding(24.dp)) {
                    Text("tvLink TV diagnostics", style = MaterialTheme.typography.titleLarge)
                    AndroidView(factory = { SurfaceView(it).also { view -> view.holder.addCallback(this@TvActivity) } },
                        modifier = Modifier.weight(1f).fillMaxWidth())
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                        log.lines.forEach { Text(it) }
                    }
                }
            }
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        currentSurface?.set(true)
        val cancelled = AtomicBoolean().also { currentSurface = it }
        val surface = holder.surface
        surfaceTiming?.stop("surface_replaced")
        val timing = ReceiverTiming().also { surfaceTiming = it; it.start() }
        worker.execute {
            runCatching {
                val candidates = listCodecs(encoder = false, emit = ::emit)
                for (candidate in candidates.filter { it.mime == AVC }) {
                    if (cancelled.get() || !surface.isValid) break
                    if (decodeFixture(surface, candidate, cancelled, timing)) break
                }
                for (candidate in candidates.filter { it.mime == HEVC }) {
                    if (cancelled.get() || !surface.isValid) break
                    if (startHevc(surface, candidate)) break
                }
            }.onFailure { emit("tv probe failed=${it.javaClass.simpleName}: ${it.message}") }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surfaceTiming?.event("surface_changed", "timeNs=${System.nanoTime()} width=$width height=$height valid=${holder.surface.isValid}")
        log.append("tv SurfaceView geometry=${width}x$height valid=${holder.surface.isValid}")
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        currentSurface?.set(true)
        surfaceTiming?.event("surface_destroyed", "timeNs=${System.nanoTime()}")
        surfaceTiming?.stop("surface_destroyed")
        surfaceTiming = null
    }

    private fun emit(line: String) = main.post { if (!destroyed) log.append(line) }

    private fun decodeFixture(
        surface: Surface, candidate: CodecCandidate, cancelled: AtomicBoolean, timing: ReceiverTiming,
    ): Boolean {
        var progress = CodecProgress(candidate.widthHeightRate)
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var outputs = 0
        val callbackSeen = AtomicBoolean()
        try {
            assets.openFd("diagnostic-avc-1080p60.mp4").use {
                extractor.setDataSource(it.fileDescriptor, it.startOffset, it.length)
            }
            val track = (0 until extractor.trackCount).first { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == AVC }
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track).apply { setInteger(MediaFormat.KEY_FRAME_RATE, FPS) }
            val decoder = MediaCodec.createByCodecName(candidate.name).also { codec = it }
            decoder.configure(format, surface, null, 0)
            progress = progress.configured()
            decoder.setOnFrameRenderedListener({ _, pts, ns ->
                if (!cancelled.get()) {
                    val arrivalNs = System.nanoTime()
                    timing.event("codec_frame_rendered", "codec=${candidate.name} ptsUs=$pts renderNs=$ns callbackNs=$arrivalNs clock=monotonic evidence=codec_callback_only")
                    if (callbackSeen.compareAndSet(false, true)) {
                        emit("tv decoder name=${candidate.name} stage=FRAME_CALLBACK ptsUs=$pts monotonicNs=$ns evidence=codec_callback_only")
                    }
                }
            }, main)
            decoder.start()
            progress = progress.started()
            emit("tv decoder name=${candidate.name} mime=$AVC stage=${progress.stage} format=$format")
            val info = MediaCodec.BufferInfo()
            var eosIn = false
            var eosOut = false
            val end = SystemClock.elapsedRealtime() + 6500
            val startNs = System.nanoTime()
            while (!cancelled.get() && !Thread.currentThread().isInterrupted && surface.isValid &&
                !eosOut && SystemClock.elapsedRealtime() < end) {
                if (!eosIn) {
                    val input = decoder.dequeueInputBuffer(4_000)
                    if (input >= 0) {
                        val buffer = requireNotNull(decoder.getInputBuffer(input))
                        val size = extractor.readSampleData(buffer, 0)
                        eosIn = size < 0
                        if (eosIn) decoder.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        else {
                            decoder.queueInputBuffer(input, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val output = decoder.dequeueOutputBuffer(info, 6_000)
                if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) emit("tv decoder outputFormat=${decoder.outputFormat}")
                if (output >= 0) {
                    eosOut = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    if (info.size > 0) {
                        val renderNs = startNs + info.presentationTimeUs * 1000L
                        val waitMs = (renderNs - System.nanoTime()) / 1_000_000L
                        if (waitMs > 20) Thread.sleep(waitMs - 16)
                        if (!cancelled.get() && surface.isValid) {
                            val submitNs = System.nanoTime()
                            decoder.releaseOutputBuffer(output, renderNs)
                            outputs++
                            timing.event("surface_submit", "codec=${candidate.name} frame=$outputs ptsUs=${info.presentationTimeUs} submitNs=$submitNs requestedRenderNs=$renderNs clock=monotonic")
                        } else decoder.releaseOutputBuffer(output, false)
                    } else decoder.releaseOutputBuffer(output, false)
                }
            }
            if (!cancelled.get() && outputs > 0) Thread.sleep(180)
            if (callbackSeen.get()) progress = progress.frame()
            emit("tv fixture name=${candidate.name} submitted=$outputs eos=$eosOut stage=${progress.stage} hdmiPresented=not_tested")
            return outputs > 0 && eosOut
        } catch (e: Exception) {
            emit("tv decoder name=${candidate.name} stage=${progress.stage} failed=${e.javaClass.simpleName}: ${e.message}")
            return false
        } finally {
            runCatching { codec?.release() }
            extractor.release()
        }
    }

    private fun startHevc(surface: Surface, candidate: CodecCandidate): Boolean {
        var codec: MediaCodec? = null
        var stage = CodecProgress(candidate.widthHeightRate)
        try {
            val decoder = MediaCodec.createByCodecName(candidate.name).also { codec = it }
            val format = MediaFormat.createVideoFormat(HEVC, WIDTH, HEIGHT).apply {
                setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            }
            decoder.configure(format, surface, null, 0)
            stage = stage.configured()
            decoder.start()
            stage = stage.started()
            emit("tv decoder name=${candidate.name} mime=$HEVC stage=${stage.stage} frames=not_tested")
            return true
        } catch (e: Exception) {
            emit("tv decoder name=${candidate.name} mime=$HEVC stage=${stage.stage} failed=${e.javaClass.simpleName}: ${e.message}")
            return false
        } finally {
            runCatching { codec?.release() }
        }
    }

    override fun onDestroy() {
        destroyed = true
        currentSurface?.set(true)
        surfaceTiming?.stop("activity_destroyed")
        surfaceTiming = null
        worker.shutdownNow()
        super.onDestroy()
    }
}
