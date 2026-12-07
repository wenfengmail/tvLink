package dev.tvlink.phone

import android.content.Context
import android.media.MediaCodec
import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.GLES20
import android.view.Surface
import dev.tvlink.diagnostics.AVC
import dev.tvlink.diagnostics.encoderFormat
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/** One Debug-only on-device run. No VD, SurfaceFlinger, network, pixels or software fallback. */
internal class DebugDirectCodecProbe(private val context: Context) {
    enum class Stage { CLAIM, CREATE_CODEC, CONFIGURE, INPUT_SURFACE, START, EGL, DRAW, SWAP, DRAIN, EOS, STOP, CLEANUP, JOURNAL, CANCEL }
    enum class Error { NONE, REJECTED, API_FAILURE, WRONG_CODEC, WRONG_SIZE, TIMEOUT, CANCELLED, JOURNAL_OVERFLOW, CLEANUP_PENDING }
    data class Failure(val stage: Stage, val error: Error)
    data class Result(val message: String, val cleanupComplete: Boolean)
    companion object {
        const val CODEC = "c2.qti.avc.encoder"
        private val gate = DirectRunGate()
    }
    private val cancelled = AtomicBoolean(false)
    private val failure = AtomicReference<Failure?>(null)
    private val cleanupFailed = AtomicBoolean(false)
    private val nativeError = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var runId = 0L
    @Volatile private var producer: Thread? = null
    private var owner: Thread? = null
    fun cancel() {
        cancelled.set(true)
        gate.cancel(runId)
        fail(Stage.CANCEL, Error.CANCELLED)
        producer?.interrupt()
    }
    private fun fail(stage: Stage, error: Error) {
        if (stage == Stage.CLEANUP || stage == Stage.STOP) cleanupFailed.set(true)
        failure.compareAndSet(null, Failure(stage, error))
    }
    fun start(busy: Boolean, finished: (Result) -> Unit): Boolean {
        if (!BuildConfig.DEBUG) return false
        val id = gate.begin(busy) ?: return false
        runId = id
        // Persist the single authorized attempt, including configure/EGL refusal. Never auto-retry.
        val directory = File(context.filesDir, "codec-direct-001")
        val claimed = runCatching { directory.mkdirs(); File(directory, "attempt-consumed").createNewFile() }.getOrDefault(false)
        if (!claimed) { gate.finish(id); return false }
        owner = Thread({ execute(directory, id, finished) }, "direct-codec-owner").also { it.start() }
        return true
    }

    private fun execute(directory: File, id: Long, finished: (Result) -> Unit) {
        var stage = Stage.CREATE_CODEC
        var codec: MediaCodec? = null
        var surface: Surface? = null
        var started = false
        var startNs = 0L
        var stopNs = 0L
        var eos = false
        var lost = 0
        var width = 0
        var height = 0
        var inputConfig = ""
        var outputConfig = ""
        var hardware = false
        var actualName = ""
        val inputs = ArrayList<DirectInput>(600) // one writer, read only after join
        val outputs = ArrayList<DirectOutput>(1202)
        val tryAgain = LongArray(14)
        val producerDone = AtomicBoolean(false)
        val windowStart = java.util.concurrent.atomic.AtomicLong(0)
        val windowStop = java.util.concurrent.atomic.AtomicLong(0)
        val eglMetadata = AtomicReference<JSONObject?>(null)
        try {
            check(gate.accepts(id))
            codec = MediaCodec.createByCodecName(CODEC)
            actualName = codec.name
            hardware = android.os.Build.VERSION.SDK_INT >= 29 && codec.codecInfo.isHardwareAccelerated
            if (actualName != CODEC || !hardware) {
                fail(stage, Error.WRONG_CODEC); error("codec")
            }
            stage = Stage.CONFIGURE
            codec.configure(encoderFormat(AVC), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            check(gate.accepts(id))
            stage = Stage.INPUT_SURFACE
            surface = codec.createInputSurface()
            stage = Stage.START
            codec.start(); started = true
            check(gate.accepts(id))
            inputConfig = codec.inputFormat.toString()
            width = codec.inputFormat.getInteger("width")
            height = codec.inputFormat.getInteger("height")
            if (width != 1920 || height != 1080) { fail(stage, Error.WRONG_SIZE); error("size") }
            val inputSurface = surface
            producer = Thread({
                try { produce(inputSurface, id, inputs, windowStart, windowStop, eglMetadata) }
                finally { producerDone.set(true) }
            }, "direct-egl-producer").also { it.start() }
            stage = Stage.DRAIN
            val info = MediaCodec.BufferInfo()
            val setupDeadline = System.nanoTime() + 5_000_000_000L
            var eosSent = false
            var drainDeadline = Long.MAX_VALUE
            // Codec dequeue/release/signal/stop/release have this single owner. No per-frame futures.
            while (!eos && !cancelled.get() && failure.get() == null) {
                val now = System.nanoTime()
                val window = windowStart.get()
                if ((window == 0L && now >= setupDeadline) ||
                    (window != 0L && now > window + DirectCadence.DURATION_NS + 2_000_000_000L)) {
                    fail(stage, Error.TIMEOUT); break
                }
                if (producerDone.get() && !eosSent) {
                    stage = Stage.EOS
                    codec.signalEndOfInputStream(); eosSent = true
                    drainDeadline = now + 2_000_000_000L
                    stage = Stage.DRAIN
                }
                if (now >= drainDeadline) { fail(stage, Error.TIMEOUT); break }
                val index = codec.dequeueOutputBuffer(info, 5_000)
                if (index >= 0) {
                    val output = DirectOutput(System.nanoTime(), info.presentationTimeUs, info.flags, info.size)
                    // Release before any telemetry: no copy, disk I/O, decoder or network backpressure.
                    codec.releaseOutputBuffer(index, false)
                    if (outputs.size < 1202) outputs.add(output) else { lost++; fail(stage, Error.JOURNAL_OVERFLOW) }
                    eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val format = codec.outputFormat
                    outputConfig = format.toString()
                    if (format.getInteger("width") != 1920 || format.getInteger("height") != 1080) {
                        fail(stage, Error.WRONG_SIZE); break
                    }
                } else if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    val bucket = if (window == 0L) 0 else (1 + (System.nanoTime() - window) / 1_000_000_000L).toInt().coerceIn(1, 13)
                    tryAgain[bucket]++
                }
            }
        } catch (error: Exception) {
            if (error is MediaCodec.CodecException) nativeError.set(error.errorCode)
            fail(stage, Error.API_FAILURE)
        }
        finally {
            cancelled.set(true)
            producer?.interrupt()
            // Stop on codec owner unblocks a stalled native swap; EGL teardown stays on producer.
            if (started) runCatching { codec?.stop() }.onFailure { fail(Stage.STOP, Error.API_FAILURE) }
            producer?.join(2_000)
            val producerAlive = producer?.isAlive == true
            if (producerAlive) fail(Stage.CLEANUP, Error.CLEANUP_PENDING)
            runCatching { codec?.release() }.onFailure { fail(Stage.CLEANUP, Error.API_FAILURE) }
            // Never release a Surface while its EGL producer still owns it.
            if (producer == null) runCatching { surface?.release() }.onFailure { fail(Stage.CLEANUP, Error.API_FAILURE) }
            val cleanupComplete = !producerAlive && !cleanupFailed.get()
            startNs = windowStart.get(); stopNs = windowStop.get()
            val capturedInputs = if (producerAlive) emptyList() else inputs.toList()
            val measurement = DirectMeasurement(startNs, stopNs, width, height, true, eos, lost,
                failure.get() != null || producerAlive || outputConfig.isEmpty(), capturedInputs, outputs)
            val qualified = DirectSummary.valid60(measurement)
            val status = if (failure.get() != null) "failed" else if (!eos || startNs == 0L ||
                stopNs-startNs < DirectCadence.DURATION_NS || outputConfig.isEmpty() ||
                capturedInputs.none { it.valid } || outputs.none { it.bytes > 0 && it.flags and 2 == 0 }) "unverified" else "success"
            val journal = File(directory, "run-$id.jsonl")
            val write = runCatching {
                journal.bufferedWriter().use { writer ->
                    fun row(value: JSONObject) { writer.write(value.toString()); writer.newLine() }
                    row(JSONObject().put("type", "header").put("schema", 1).put("run_id", id)
                        .put("clock", "System.nanoTime_ns").put("codec", actualName).put("hardware", hardware)
                        .put("requested_config", encoderFormat(AVC).toString()).put("actual_input_config", inputConfig)
                        .put("actual_output_config", outputConfig).put("width", width).put("height", height)
                        .put("start_ns", startNs).put("duration_ns", DirectCadence.DURATION_NS)
                        .put("pattern", "original_gles_scissor_grid_moving_block").put("egl", eglMetadata.get()))
                    capturedInputs.forEachIndexed { sequence, it -> row(JSONObject().put("type", "input").put("sequence", sequence).put("slot", it.slot)
                        .put("swap_start_ns", it.startNs).put("swap_end_ns", it.endNs).put("pts_us", it.ptsUs)
                        .put("swap_success", it.valid).put("valid", it.valid)) }
                    outputs.forEachIndexed { sequence, it -> row(JSONObject().put("type", "output").put("sequence", sequence).put("time_ns", it.timeNs)
                        .put("pts_us", it.ptsUs).put("flags", it.flags).put("bytes", it.bytes)) }
                    tryAgain.forEachIndexed { bucket, count -> row(JSONObject().put("type", "try_again").put("second", bucket-1).put("count", count)) }
                    row(JSONObject().put("type", "footer").put("run_id", id).put("status", status)
                        .put("stop_ns", stopNs).put("footer_ns", System.nanoTime()).put("eos", eos)
                        .put("lost", lost).put("producer_alive", producerAlive).put("valid60", qualified)
                        .put("cleanup_complete", cleanupComplete)
                        .put("stage_error", failure.get()?.stage?.name ?: Stage.STOP.name)
                        .put("error", failure.get()?.error?.name ?: Error.NONE.name)
                        .put("native_error", nativeError.get())
                        .put("input_records", capturedInputs.size)
                        .put("valid_produced", capturedInputs.count { it.valid })
                        .put("source_missing_slots", 600 - capturedInputs.count { it.valid })
                        .put("outputs", outputs.size).put("product_pass", false))
                }
            }
            if (cleanupComplete) gate.finish(id) // Fail closed if native teardown remains pending.
            finished(Result(if (write.isFailure) "failed JOURNAL/API_FAILURE；证据写入失败" else
                "$status；valid60=$qualified；仅诊断。数字原件：${journal.absolutePath}" +
                    (failure.get()?.let { "；${it.stage}/${it.error}" } ?: "") +
                    (if (!cleanupComplete) "；native清理未完成，保持连接门禁关闭" else ""), cleanupComplete))
        }
    }

    private fun produce(surface: Surface, id: Long, inputs: MutableList<DirectInput>,
        start: java.util.concurrent.atomic.AtomicLong, stop: java.util.concurrent.atomic.AtomicLong,
        metadata: AtomicReference<JSONObject?>) {
        var stage = Stage.EGL
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        var contextEgl = EGL14.EGL_NO_CONTEXT
        var window = EGL14.EGL_NO_SURFACE
        try {
            check(gate.accepts(id))
            check(display != EGL14.EGL_NO_DISPLAY)
            check(EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 0))
            val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
            val count = IntArray(1)
            check(EGL14.eglChooseConfig(display, intArrayOf(EGL14.EGL_RED_SIZE,8,EGL14.EGL_GREEN_SIZE,8,
                EGL14.EGL_BLUE_SIZE,8,EGL14.EGL_RENDERABLE_TYPE,EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE,EGL14.EGL_WINDOW_BIT,0x3142,1,EGL14.EGL_NONE),0,configs,0,1,count,0) && count[0] == 1)
            contextEgl = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION,2,EGL14.EGL_NONE),0)
            check(contextEgl != EGL14.EGL_NO_CONTEXT)
            window = EGL14.eglCreateWindowSurface(display,configs[0],surface,intArrayOf(EGL14.EGL_NONE),0)
            check(window != EGL14.EGL_NO_SURFACE)
            check(EGL14.eglMakeCurrent(display,window,window,contextEgl))
            val w=IntArray(1); val h=IntArray(1)
            check(EGL14.eglQuerySurface(display,window,EGL14.EGL_WIDTH,w,0))
            check(EGL14.eglQuerySurface(display,window,EGL14.EGL_HEIGHT,h,0))
            if (w[0] != 1920 || h[0] != 1080) { fail(stage, Error.WRONG_SIZE); error("egl_size") }
            metadata.set(JSONObject().put("width",w[0]).put("height",h[0])
                .put("recordable_android",true).put("renderer",GLES20.glGetString(GLES20.GL_RENDERER))
                .put("version",GLES20.glGetString(GLES20.GL_VERSION)))
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER,0)
            GLES20.glViewport(0,0,1920,1080)
            check(EGL14.eglSwapInterval(display,0))
            if (!gate.accepts(id)) return
            val anchor = System.nanoTime(); start.set(anchor)
            var lastSlot = -1
            while (!cancelled.get() && gate.accepts(id)) {
                val now = System.nanoTime()
                val slot = DirectCadence.slot(anchor,now)
                if (slot < 0) break
                if (slot <= lastSlot) {
                    LockSupport.parkNanos((DirectCadence.deadline(anchor,lastSlot+1)-now).coerceAtLeast(1))
                    continue
                }
                lastSlot = slot // Never catch up, repeat a slot, or enqueue a missed frame.
                stage = Stage.DRAW
                draw(slot)
                check(GLES20.glGetError() == GLES20.GL_NO_ERROR)
                val swapStart = System.nanoTime()
                // Draw that overran its slot is discarded; the next iteration draws a fresh slot.
                if (DirectCadence.slot(anchor,swapStart) != slot) continue
                stage = Stage.SWAP
                check(EGLExt.eglPresentationTimeANDROID(display,window,swapStart))
                val success = EGL14.eglSwapBuffers(display,window)
                val swapEnd = System.nanoTime()
                inputs.add(DirectInput(slot,swapStart,swapEnd,DirectCadence.ptsUs(swapStart),success))
                if (!success) { fail(stage, Error.REJECTED); break }
            }
        } catch (_: Exception) { nativeError.set(EGL14.eglGetError()); fail(stage, Error.API_FAILURE) }
        finally {
            stop.set(System.nanoTime())
            if (display != EGL14.EGL_NO_DISPLAY) {
                if (!EGL14.eglMakeCurrent(display,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT)) fail(Stage.CLEANUP,Error.API_FAILURE)
                if (window != EGL14.EGL_NO_SURFACE && !EGL14.eglDestroySurface(display,window)) fail(Stage.CLEANUP,Error.API_FAILURE)
                if (contextEgl != EGL14.EGL_NO_CONTEXT && !EGL14.eglDestroyContext(display,contextEgl)) fail(Stage.CLEANUP,Error.API_FAILURE)
                if (!EGL14.eglTerminate(display)) fail(Stage.CLEANUP,Error.API_FAILURE)
                EGL14.eglReleaseThread()
            }
            // In timeout teardown owner avoids releasing Surface concurrently with this thread.
            runCatching { surface.release() }.onFailure { fail(Stage.CLEANUP, Error.API_FAILURE) }
        }
    }
    private fun draw(slot: Int) {
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glClearColor((slot % 97) / 96f, (slot % 59) / 58f, (slot % 31) / 30f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
        GLES20.glClearColor(1f,1f,1f,1f)
        for (x in 0 until 1920 step 48) { GLES20.glScissor(x,0,1,1080); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT) }
        for (y in 0 until 1080 step 48) { GLES20.glScissor(0,y,1920,1); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT) }
        GLES20.glClearColor(0f,0f,0f,1f)
        GLES20.glScissor((slot*13)%1760,(slot*7)%920,160,160); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
    }
}
