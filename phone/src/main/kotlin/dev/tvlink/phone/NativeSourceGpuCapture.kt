package dev.tvlink.phone

import android.graphics.SurfaceTexture
import android.opengl.*
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import dev.tvlink.timing.NumericJournal
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Private target capture. Native-source qualification remains Debug-only. All EGL/GL/SurfaceTexture operations stay on one GPU owner.
 * Owns capture Surface and EGL window, never owns/releases the codec's input Surface.
 */
internal class NativeSourceGpuCapture(
    files: File, private val request: Long, private val input: Surface,
    private val current: () -> Boolean, private val sourceLive: () -> Boolean,
    private val nativeSource: Boolean = true,
    diagnostics: Boolean = false,
    private val onFailure: (Throwable) -> Unit,
) {
    private val directory = CapturePathPolicy.optionalDiagnostics(diagnostics) {
        File(files, "capturegpu/run-${UUID.randomUUID()}").apply { check(mkdirs()) }
    }
    private val gpuOwner = GpuThreadOwner()
    private val state = GpuCaptureState(request, nativeSource)
    private val pacer = CapturePacer(request)
    private var pendingSequence = 0L
    private var pendingTimestamp = 0L
    private val cancelled = AtomicBoolean()
    private val cleaned = AtomicBoolean()
    private val cleanupFailed = AtomicBoolean()
    private val ready = CountDownLatch(1)
    private val done = CountDownLatch(1)
    private val claimedLease = check(lease.claim(this)) { "Prior GPU owner cleanup_pending" }
    private val thread = HandlerThread("tvlink-source-gpu").apply { start() }
    private val handler = Handler(thread.looper)
    private val callbackHandler = Handler(Looper.getMainLooper())
    @Volatile private var failure: Throwable? = null
    @Volatile private var codecStarted = false
    @Volatile private var preparing = false
    @Volatile private var capture: Surface? = null
    private var texture: SurfaceTexture? = null
    private var display = EGL14.EGL_NO_DISPLAY
    private var eglContext = EGL14.EGL_NO_CONTEXT
    private var window = EGL14.EGL_NO_SURFACE
    private var textureId = 0
    private var program = 0
    private var position = -1
    private var uv = -1
    private var matrixUniform = -1
    private var sampler = -1
    private val transform = FloatArray(16)
    private val vertices = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f,-1f,0f,0f, 1f,-1f,1f,0f, -1f,1f,0f,1f, 1f,1f,1f,1f)); position(0)
    }
    private var width = 0
    private var height = 0
    @Volatile private var swaps = 0L
    private var snapshotRejected = 0L
    private val metadata = JSONObject().put("schema", 2).put("request", request)
        .put("phase_record", "type10: ns request phase(1_PREPARE_2_FORMAL_3_CANCEL) sequence discarded")
        .put("frame_reason_8", "PREPARE_not_formal_source_identity")
        .put("snapshot_reject_record", "type11: ns sequence original_timestamp frame_decision total")
        .put("created_ns", System.nanoTime()).put("clock", "phone_System.nanoTime_capture_ns_encoder_us")
        .put("pacer_hz", 60).put("pacer_version", 1).put("native_source", nativeSource)
        .put("rebind", "same_GPU_VD_task_encoder_capture_and_drain_continue_unsent_GOP_accounted")
        .put("evidence", "SurfaceTexture_timestamp_and_GPU_swap_not_source_frameid_or_TV_panel")
        .put("default_width", 1920).put("default_height", 1080).put("recordable", true)
    @Volatile private var writerFailed = false
    private val journal = CapturePathPolicy.optionalDiagnostics(directory != null) {
        NumericJournal(61, 64_000, 2048, onFailure = {
        writerFailed = true
        runCatching { File(directory, "writer-failure.txt").writeText(it.javaClass.simpleName) }
    }) { File(checkNotNull(directory), "gpu.v1.bin").outputStream() }
    }
    private val timer = CapturePathPolicy.optionalDiagnostics(journal != null) {
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "tvlink-gpu-journal-bound").apply { isDaemon = true }
    }
    }
    private val sealed = AtomicBoolean()
    private val listener = SurfaceTexture.OnFrameAvailableListener {
        val ns = System.nanoTime()
        val result = state.callback(request, ns)
        journal?.record(1, ns, request, state.sequence, result.ordinal.toLong())
        if (result == GpuCaptureState.Callback.SCHEDULE && !handler.post(drawFrame)) fail(IllegalStateException("GPU dispatch rejected"))
    }
    private val drawFrame = object : Runnable {
        override fun run() {
            if (cancelled.get()) return
            val seq = state.claim()
            if (seq == 0L) return
            try {
                gpuOwner.checkCurrent()
                check(current()) { "GPU owner revoked" }
                val receipt = state.claimedReceiptNs
                val updateStart = System.nanoTime()
                checkNotNull(texture).updateTexImage()
                val updateEnd = System.nanoTime()
                val timestamp = checkNotNull(texture).timestamp
                checkNotNull(texture).getTransformMatrix(transform)
                journal?.record(2, updateEnd, seq, timestamp, updateStart, receipt, width.toLong(), height.toLong())
                // Preparation latches may draw only after an actual encoder-owner observation.
                if (codecStarted && !preparing) check(sourceLive()) { "Capture target terminal/heartbeat/owner lost" }
                val decision = state.frame(request, timestamp, updateEnd, width, height)
                journal?.record(3, System.nanoTime(), seq, timestamp, decision.ordinal.toLong(),
                    state.sourceDecision.ordinal.toLong(), state.capturedUnique, state.rejected)
                val eligible = decision == GpuCaptureState.Frame.ACCEPT || decision == GpuCaptureState.Frame.PREPARE
                val ownerLive = sourceLive()
                if (eligible && !ownerLive) {
                    snapshotRejected++
                    journal?.record(11, System.nanoTime(), seq, timestamp, decision.ordinal.toLong(), snapshotRejected)
                }
                if (eligible && ownerLive) {
                    check(pacer.offer(request, seq, timestamp, updateEnd)) { "GPU pacer candidate rejected" }
                    pendingSequence = seq; pendingTimestamp = timestamp
                    journal?.record(7, System.nanoTime(), seq, timestamp, pacer.replaced, pacer.rejected, pacer.submitted, updateEnd)
                    scheduleTick()
                } else {
                    pacer.discard()
                    journal?.record(9, System.nanoTime(), seq, timestamp, pacer.discarded, decision.ordinal.toLong())
                }
                if (state.finish() && !handler.post(this)) error("GPU reschedule rejected")
            } catch (e: Exception) { if (!cancelled.get()) fail(e); cleanupOnOwner() }
        }
    }

    private fun scheduleTick() {
        val now = System.nanoTime()
        val deadline = pacer.schedule(now) ?: return
        // Round up to Handler milliseconds. No early-spin/repeated post or catch-up burst.
        val delayMs = (deadline - now + 999_999) / 1_000_000
        check(handler.postDelayed(submitFrame, delayMs)) { "GPU tick dispatch rejected" }
    }

    private val submitFrame = Runnable {
        try {
            gpuOwner.checkCurrent()
            if (!cancelled.get()) {
                val now = System.nanoTime()
                val candidate = pacer.tick(request, now)
                if (candidate != null) {
                    check(codecStarted && current() && sourceLive()) { "GPU submit owner revoked" }
                    check(candidate.sequence == pendingSequence && candidate.timestampNs == pendingTimestamp)

                    if (cancelled.get() || !current() || !sourceLive()) return@Runnable
                    val drawStart = System.nanoTime()
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                    GLES20.glViewport(0, 0, width, height)
                    GLES20.glUseProgram(program)
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
                    GLES20.glUniform1i(sampler, 0)
                    GLES20.glUniformMatrix4fv(matrixUniform, 1, false, transform, 0)
                    vertices.position(0)
                    GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 16, vertices)
                    vertices.position(2)
                    GLES20.glVertexAttribPointer(uv, 2, GLES20.GL_FLOAT, false, 16, vertices)
                    GLES20.glEnableVertexAttribArray(position); GLES20.glEnableVertexAttribArray(uv)
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    check(GLES20.glGetError() == GLES20.GL_NO_ERROR) { "GPU draw failed" }
                    journal?.record(4, System.nanoTime(), candidate.sequence, candidate.timestampNs, drawStart, width.toLong(), height.toLong(), 1)
                    if (cancelled.get() || !current() || !sourceLive()) return@Runnable
                    val swapStart = System.nanoTime()
                    check(EGLExt.eglPresentationTimeANDROID(display, window, candidate.timestampNs))
                    val success = EGL14.eglSwapBuffers(display, window)
                    journal?.record(5, System.nanoTime(), candidate.sequence, candidate.timestampNs, swapStart, if (success) 1 else 0, width.toLong(), height.toLong())
                    check(success) { "GPU native swap failed" }
                    swaps++

                    journal?.record(8, System.nanoTime(), candidate.sequence, candidate.timestampNs,
                        now, pacer.replaced, pacer.rejected, pacer.submitted)
                }
                scheduleTick()
            }
        } catch (e: Exception) { if (!cancelled.get()) fail(e); cleanupOnOwner() }
    }

    init {
        save()
        timer?.schedule({ sealJournal() }, 75, TimeUnit.SECONDS)
        check(handler.post {
            try { initialize() } catch (e: Exception) { if (!cancelled.get()) fail(e); cleanupOnOwner() }
            finally { ready.countDown() }
        })
    }

    fun awaitCapture(): Surface {
        check(ready.await(1500, TimeUnit.MILLISECONDS)) { "GPU initialization timeout cleanup_pending" }
        failure?.let { throw IllegalStateException("GPU initialization failed", it) }
        check(!cancelled.get() && current())
        return checkNotNull(capture)
    }

    private fun onOwner(action: () -> Unit) {
        val barrier = CountDownLatch(1)
        val error = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        check(handler.post { try { gpuOwner.checkCurrent(); action() } catch (e: Throwable) { error.set(e) } finally { barrier.countDown() } })
        check(barrier.await(1000, TimeUnit.MILLISECONDS)) { "GPU phase barrier timeout cleanup_pending" }
        error.get()?.let { throw IllegalStateException("GPU phase failed", it) }
    }

    fun prepare(encoderStartReturnNs: Long) = onOwner {
        check(!cancelled.get() && current() && state.prepare(request))
        preparing = true; codecStarted = true
        synchronized(metadata) { metadata.put("encoder_start_return_ns", encoderStartReturnNs).put("prepare_ns", System.nanoTime()); save() }
        journal?.record(10, System.nanoTime(), request, 1)
    }

    fun correlate(captureRun: String, sourceBoundary: LongArray) {
        synchronized(metadata) {
            metadata.put("capture_run", captureRun).put("source_boundary_v2", JSONArray(sourceBoundary.toList())); save()
        }
    }

    fun start(boundary: LongArray) = onOwner {
        check(nativeSource)
        check(!cancelled.get() && current() && sourceLive())
        // Serialize with update/draw/swap: no preparation pending texture crosses the formal barrier.
        handler.removeCallbacks(submitFrame)
        pacer.discard()
        // Drain its reserved tick without changing the original 60Hz slot algorithm.
        pacer.tick(request, System.nanoTime())
        pendingSequence = 0; pendingTimestamp = 0
        check(state.start(request, boundary)) { "GPU source boundary rejected" }
        synchronized(metadata) {
            metadata.put("source_boundary_v2", JSONArray(boundary.toList())).put("formal_ns", System.nanoTime())
            save()
        }
        preparing = false; codecStarted = true
        journal?.record(10, System.nanoTime(), request, 2, state.sequence, pacer.discarded)
        // No draw is posted here. A new captured callback must supply the next timestamp.
    }

    fun startTarget() {
        check(!nativeSource && !cancelled.get() && current() && sourceLive())
        check(state.startTarget(request, true)) { "GPU target owner rejected" }
        synchronized(metadata) { metadata.put("formal_ns", System.nanoTime()); save() }
        codecStarted = true
    }

    fun cancel() {
        if (cancelled.compareAndSet(false,true)) journal?.record(10, System.nanoTime(), request, 3, state.sequence, pacer.discarded)
        preparing = false; codecStarted = false; state.cancel(); pacer.cancel()
    }

    /** False means codec/target must remain retained and connection must stay closed. */
    fun stopBounded(): Boolean {
        cancel()
        handler.post { cleanupOnOwner() }
        val finished = done.await(1000, TimeUnit.MILLISECONDS)
        if (finished) thread.join(250)
        // Listener removal happens on GPU owner; drain already queued listener messages before sealing.
        val callbackBarrier = CountDownLatch(1)
        val callbacksDrained = finished && callbackHandler.post { callbackBarrier.countDown() } &&
            callbackBarrier.await(250, TimeUnit.MILLISECONDS)
        val ok = finished && !thread.isAlive && callbacksDrained && !cleanupFailed.get()
        synchronized(metadata) {
            metadata.put("gpu_thread_terminated", !thread.isAlive).put("callbacks_drained", callbacksDrained)
                .put("cleanup_pending", !finished || thread.isAlive || !callbacksDrained)
                .put("cleanup_success", ok).put("status", if (ok) "unverified" else "failed_or_cleanup_pending")
            save()
        }
        sealJournal()
        if (ok) check(lease.release(this,true,true,true))
        return ok
    }

    private fun fail(e: Throwable) {
        failure = failure ?: e
        cancel()
        synchronized(metadata) { metadata.put("failure", e.javaClass.simpleName); save() }
        onFailure(e)
    }

    private fun initialize() {
        gpuOwner.bind()
        check(!cancelled.get() && current())
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1))
        check(EGL14.eglQueryString(display,EGL14.EGL_EXTENSIONS)?.split(' ')
            ?.contains("EGL_ANDROID_presentation_time") == true) { "EGL timestamp extension unavailable" }
        val configs = arrayOfNulls<EGLConfig>(1); val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, intArrayOf(EGL14.EGL_RED_SIZE,8,EGL14.EGL_GREEN_SIZE,8,
            EGL14.EGL_BLUE_SIZE,8,EGL14.EGL_RENDERABLE_TYPE,EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE,EGL14.EGL_WINDOW_BIT,0x3142,1,EGL14.EGL_NONE),0,configs,0,1,count,0) && count[0] == 1)
        eglContext = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION,2,EGL14.EGL_NONE),0)
        check(eglContext != EGL14.EGL_NO_CONTEXT)
        window = EGL14.eglCreateWindowSurface(display,configs[0],input,intArrayOf(EGL14.EGL_NONE),0)
        check(window != EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display,window,window,eglContext))
        check(GLES20.glGetString(GLES20.GL_EXTENSIONS)?.split(' ')
            ?.contains("GL_OES_EGL_image_external") == true) { "External texture extension unavailable" }
        val size = IntArray(1)
        check(EGL14.eglQuerySurface(display,window,EGL14.EGL_WIDTH,size,0)); width = size[0]
        check(EGL14.eglQuerySurface(display,window,EGL14.EGL_HEIGHT,size,0)); height = size[0]
        check(width == 1920 && height == 1080) { "Non-native encoder Surface size" }
        check(EGL14.eglSwapInterval(display,0))
        GLES20.glGenTextures(1,size,0); textureId = size[0]
        check(textureId != 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_MIN_FILTER,GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_MAG_FILTER,GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_WRAP_S,GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_WRAP_T,GLES20.GL_CLAMP_TO_EDGE)
        program = linkProgram()
        position = GLES20.glGetAttribLocation(program,"p"); uv = GLES20.glGetAttribLocation(program,"uv")
        matrixUniform = GLES20.glGetUniformLocation(program,"m"); sampler = GLES20.glGetUniformLocation(program,"s")
        check(position >= 0 && uv >= 0 && matrixUniform >= 0 && sampler >= 0)
        texture = SurfaceTexture(textureId).apply {
            setDefaultBufferSize(1920,1080)
            setOnFrameAvailableListener(listener, callbackHandler)
        }
        capture = Surface(texture)
        check(GLES20.glGetError() == GLES20.GL_NO_ERROR && !cancelled.get() && current())
        synchronized(metadata) { metadata.put("egl_width",width).put("egl_height",height); save() }
    }

    private fun linkProgram(): Int {
        fun shader(type: Int, code: String): Int {
            val id = GLES20.glCreateShader(type)
            try {
                GLES20.glShaderSource(id,code); GLES20.glCompileShader(id)
                val status = IntArray(1); GLES20.glGetShaderiv(id,GLES20.GL_COMPILE_STATUS,status,0)
                check(status[0] == GLES20.GL_TRUE) { "OES shader compile failed" }
                return id
            } catch (e: Exception) { GLES20.glDeleteShader(id); throw e }
        }
        val v = shader(GLES20.GL_VERTEX_SHADER,"attribute vec2 p; attribute vec2 uv; uniform mat4 m; varying vec2 t; void main(){gl_Position=vec4(p,0.,1.);t=(m*vec4(uv,0.,1.)).xy;}")
        var f = 0; var p = 0
        try {
            f = shader(GLES20.GL_FRAGMENT_SHADER,"#extension GL_OES_EGL_image_external : require\nprecision mediump float; varying vec2 t; uniform samplerExternalOES s; void main(){gl_FragColor=texture2D(s,t);}")
            p = GLES20.glCreateProgram(); GLES20.glAttachShader(p,v); GLES20.glAttachShader(p,f); GLES20.glLinkProgram(p)
            val status = IntArray(1); GLES20.glGetProgramiv(p,GLES20.GL_LINK_STATUS,status,0)
            check(status[0] == GLES20.GL_TRUE) { "OES shader link failed" }
            return p
        } catch (e: Exception) { if (p != 0) GLES20.glDeleteProgram(p); throw e }
        finally { GLES20.glDeleteShader(v); if (f != 0) GLES20.glDeleteShader(f) }
    }

    private fun cleanupOnOwner() {
        gpuOwner.checkCurrent()
        if (!cleaned.compareAndSet(false,true)) return
        cancel()
        fun release(action: () -> Unit) { try { action() } catch (e: Exception) { cleanupFailed.set(true); fail(e) } }
        handler.removeCallbacks(drawFrame)
        handler.removeCallbacks(submitFrame)
        // Listener removal and every SurfaceTexture/GL destruction occur on this owner.
        release { texture?.setOnFrameAvailableListener(null) }
        release { capture?.release(); capture = null }
        release { texture?.release(); texture = null }
        release { if (program != 0) GLES20.glDeleteProgram(program) }
        release { if (textureId != 0) GLES20.glDeleteTextures(1,intArrayOf(textureId),0) }
        if (display != EGL14.EGL_NO_DISPLAY) {
            release { check(EGL14.eglMakeCurrent(display,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT)) }
            release { if (window != EGL14.EGL_NO_SURFACE) check(EGL14.eglDestroySurface(display,window)) }
            release { if (eglContext != EGL14.EGL_NO_CONTEXT) check(EGL14.eglDestroyContext(display,eglContext)) }
            release { check(EGL14.eglTerminate(display)) }
            release { check(EGL14.eglReleaseThread()) }
        }
        thread.quitSafely()
        done.countDown()
    }

    private fun save() = synchronized(metadata) {
        if (directory == null) return@synchronized
        runCatching { File(directory,"metadata.json").writeText(metadata.toString(2)+"\n") }
            .onFailure { metadata.put("metadata_write_failure",it.javaClass.simpleName) }
        Unit
    }
    private fun sealJournal() {
        if (!sealed.compareAndSet(false,true)) return
        val journal = journal ?: return
        val ns = System.nanoTime()
        val totals = state.totals()
        journal.record(6,ns,request,totals[0],totals[1],totals[2],totals[3],totals[4])
        journal.finish(ns)
        val writerClosed = journal.awaitWriter(1000)
        synchronized(metadata) { metadata.put("end_ns",ns).put("swaps",swaps).put("snapshot_rejected",snapshotRejected).put("late_callbacks",totals[5])
            .put("pacer_replaced",pacer.replaced).put("pacer_rejected",pacer.rejected)
            .put("pacer_submitted",pacer.submitted).put("pacer_cancelled",pacer.cancelledCandidates)
            .put("pacer_discarded",pacer.discarded)
            .put("writer_closed",writerClosed).put("writer_failed",writerFailed); save() }
        timer?.shutdown()
    }

    companion object {
        private val lease = GpuCaptureLease<NativeSourceGpuCapture>()
        fun requireIdle() = check(lease.idle()) { "GPU owner active/cleanup_pending; new target blocked" }
    }
}
