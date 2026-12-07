package dev.tvlink.receiver

import android.content.Context
import android.content.Intent
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import dev.tvlink.protocol.ProbeMedia
import java.io.BufferedInputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/** Own-source local diagnosis only. Never creates a product session, socket or input channel. */
class TvLocalReplayActivity : ComponentActivity(), SurfaceHolder.Callback {
    private val run = LocalReplayRun()
    private val reason = AtomicInteger(0) // 1=complete,2=cancelled,3=fixture,4=codec,5=INVALID_REPLAY,6=evidence
    private val main = Handler(Looper.getMainLooper())
    private var directory: File? = null
    private var worker: Thread? = null
    private var launched = false
    private lateinit var view: SurfaceView
    private var geometry = SurfaceGeometry()
    private val deadline = Runnable { cancel(5) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        directory = if (savedInstanceState == null && BuildConfig.DEBUG) consume(intent.getStringExtra(KEY)) else null
        if (directory == null) { finish(); return }
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        view = SurfaceView(this)
        view.holder.setFixedSize(1920, 1080)
        view.holder.addCallback(this)
        val box = android.widget.FrameLayout(this).apply { setBackgroundColor(android.graphics.Color.BLACK) }
        box.addView(view)
        // Match a 16:9 Surface to available geometry; physical panel is never inferred from this.
        box.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            val width = r-l; val height = b-t
            if (width > 0 && height > 0) {
                val w = minOf(width, height * 16 / 9); val h = w * 9 / 16
                if (view.layoutParams.width != w || view.layoutParams.height != h) {
                    view.layoutParams = android.widget.FrameLayout.LayoutParams(w, h, android.view.Gravity.CENTER)
                }
            }
        }
        setContentView(box)
    }
    override fun surfaceCreated(holder: SurfaceHolder) {
        geometry = SurfaceGeometry(geometry.generation+1)
    }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        geometry = SurfaceGeometry(geometry.generation, width, height)
        if (launched) { cancel(2); return }
        if (width != 1920 || height != 1080 || !holder.surface.isValid) { cancel(5); return }
        launched = true
        val destination = holder.surface
        val observedGeometry = geometry
        worker = Thread({ execute(destination, observedGeometry) }, "tvlink-local-replay").apply { start() }
    }
    override fun surfaceDestroyed(holder: SurfaceHolder) { cancel(2) }
    override fun onStop() { cancel(2); super.onStop() }
    override fun onDestroy() { cancel(2); super.onDestroy() }
    private fun cancel(code: Int) {
        val changed = reason.compareAndSet(0, code)
        run.stop()
        if (changed) worker?.interrupt()
        main.removeCallbacks(deadline)
        if (!isFinishing) finish()
    }
    private fun input() = BufferedInputStream(assets.open(LocalReplayFixture.ASSET), 65536)
    private fun execute(surface: android.view.Surface, observed: SurfaceGeometry) {
        val dir = directory ?: return
        var decoder: AsyncDecoder? = null
        var timeline: DecoderTimeline? = null
        var releaseOk = false
        var submitted = 0
        val outputs = AtomicInteger()
        val callbackIndex = AtomicReference<LocalReplayCallbackIndex?>()
        val unboundCallbacks = AtomicInteger()
        val unboundPts = java.util.concurrent.atomic.AtomicLongArray(64)
        val unboundArrival = java.util.concurrent.atomic.AtomicLongArray(64)
        val pts = LongArray(3597)
        val ids = LongArray(3597)
        var phase = 3
        try {
            check(reason.get() == 0)
            check(LocalReplayFixture.validate(::input) == 3597)
            // Numeric callback index prepared before codec start; no payload retained across AUs.
            LocalReplayFixture(input()).use { f ->
                var i = 0
                while (true) {
                    val au = f.next() ?: break
                    ids[i] = au.frame.id; pts[i] = au.frame.ptsUs; i++
                }
                check(i == 3597 && f.request == ORIGINAL_REQUEST)
            }
            check(reason.get() == 0 && surface.isValid)
            phase = 6
            timeline = checkNotNull(DecoderTimeline.open(dir, "0", ORIGINAL_REQUEST))
            timeline.display(this, observed, surface.isValid)
            val schemaDeadline = System.nanoTime()+1_000_000_000L
            while (File(dir, "timing.v2.bin.part").length() < 32) {
                check(reason.get() == 0 && System.nanoTime() < schemaDeadline)
                LockSupport.parkNanos(1_000_000L)
                if (Thread.interrupted()) throw InterruptedException()
            }
            LocalReplayFixture(input(), run::codecPts).use { fixture ->
                File(dir, "feed.csv").bufferedWriter(Charsets.US_ASCII, 65536).use { feed ->
                    feed.write("orig_au,orig_pts_us,codec_pts_us,first_original_pts_us,tv_origin_us,flags,scheduled_due_ns,actual_submit_begin_ns,actual_submit_end_ns,lateness_ns,outcome\n")
                    phase = 4
                    val d = AsyncDecoder(ORIGINAL_REQUEST,
                        { run.current() && reason.get() == 0 && surface.isValid }, {},
                        { reason.compareAndSet(0, 4); run.stop(); worker?.interrupt() }, timeline,
                        finishTimeline = false, outputReleased = { outputs.incrementAndGet() })
                    decoder = d
                    val mediaFormat = MediaFormat.createVideoFormat("video/avc", ProbeMedia.WIDTH, ProbeMedia.HEIGHT).apply {
                        setInteger(MediaFormat.KEY_FRAME_RATE, ProbeMedia.FPS)
                        setByteBuffer("csd-0", ByteBuffer.wrap(fixture.csd[0]))
                        setByteBuffer("csd-1", ByteBuffer.wrap(fixture.csd[1]))
                    }
                    // current() is false until start returns; no media is submitted before the fixed clock origin.
                    d.start("OMX.amlogic.avc.decoder.awesome", mediaFormat, surface) { p, _ ->
                        val index = callbackIndex.get()
                        val now = System.nanoTime()
                        val valid = if (index == null) {
                            val i = unboundCallbacks.getAndIncrement()
                            if (i < 64) { unboundPts.set(i, p); unboundArrival.set(i, now) }
                            false
                        } else index.record(p, now, run.current() && reason.get() == 0)
                        if (!valid) { reason.compareAndSet(0, 6); run.stop(); worker?.interrupt() }
                    }
                    check(reason.get() == 0 && surface.isValid)
                    phase = 5
                    run.start(System.nanoTime())
                    run.bindPts(fixture.request, fixture.firstPtsUs)
                    callbackIndex.set(LocalReplayCallbackIndex(ids, pts, fixture.firstPtsUs, run.tvOriginUs))
                    main.postDelayed(deadline, 62_500)
                    File(dir, "config.csv").writeText("schema,request,width,height,fps,release_boolean,origin_ns,pts_mode,first_original_pts_us,tv_origin_us\n1,$ORIGINAL_REQUEST,1920,1080,60,1,${run.originNs},1,${run.firstOriginalPtsUs},${run.tvOriginUs}\n", Charsets.US_ASCII)
                    val trace = ReceiverTrace { _, _ -> }
                    while (true) {
                        check(run.current() && reason.get() == 0 && surface.isValid)
                        val au = fixture.next() ?: break
                        val due = run.due(au.relativeDueNs)
                        while (run.current()) {
                            val remaining = due-System.nanoTime()
                            if (remaining <= 0) break
                            LockSupport.parkNanos(minOf(remaining, 5_000_000L))
                            if (Thread.interrupted()) throw InterruptedException()
                        }
                        check(run.current() && reason.get() == 0)
                        val begin = System.nanoTime()
                        val late = run.lateness(due, begin)
                        var queued = false
                        var end = begin
                        var outcome = 0 // 1=queued,0=not queued,-1=exception/cancel,-2=late/deadline
                        try {
                            if (late < 100_000_000L && begin-run.originNs < 63_000_000_000L) {
                                trace.begin(ORIGINAL_REQUEST, au.frame.id, au.frame.ptsUs, au.frame.size)
                                timeline.receiver.row(DecoderTimeline.RX, begin, au.frame.id, au.frame.ptsUs, 0, 0, 0, 0)
                                queued = d.submit(au.frame, trace, begin)
                                outcome = if (queued) 1 else 0
                            } else outcome = -2
                        } catch (e: Exception) {
                            outcome = -1
                            throw e
                        } finally {
                            end = System.nanoTime()
                            feed.write("${au.frame.id},${au.originalPtsUs},${au.frame.ptsUs},${run.firstOriginalPtsUs},${run.tvOriginUs},${au.flags},$due,$begin,$end,$late,$outcome\n")
                        }
                        if (queued) submitted++
                        check(run.validSubmission(due, begin, end, queued))
                    }
                    val drainEnd = minOf(System.nanoTime()+2_500_000_000L, run.originNs+62_500_000_000L)
                    // Fixed bounded diagnostic drain; no EOS, no reset, no product buffering.
                    while (run.current() && reason.get() == 0 && System.nanoTime() < drainEnd) {
                        LockSupport.parkNanos(5_000_000L)
                        if (Thread.interrupted()) throw InterruptedException()
                    }
                    check(run.current() && reason.compareAndSet(0, 1))
                }
            }
        } catch (_: Exception) {
            reason.compareAndSet(0, phase)
        } finally {
            run.stop()
            // Interrupt only wakes feeding; release still gets its original bounded owner cleanup.
            Thread.interrupted()
            releaseOk = runCatching { decoder?.release() ?: true }.getOrDefault(false)
            if (!releaseOk) reason.set(4)
            timeline?.control?.row(DecoderTimeline.STOP, System.nanoTime(), ORIGINAL_REQUEST, a=reason.get().toLong(), b=if (releaseOk) 1 else 0)
            timeline?.finish()
            val sealDeadline = System.nanoTime()+400_000_000L
            if (timeline != null) while (!File(dir, "timing.v2.bin").isFile && System.nanoTime() < sealDeadline) {
                LockSupport.parkNanos(1_000_000L)
            }
            if (timeline != null && !File(dir, "timing.v2.bin").isFile) reason.set(6)
            runCatching {
                val index = callbackIndex.get()
                File(dir, "callback-counts.csv").bufferedWriter(Charsets.US_ASCII).use { out ->
                    out.write("orig_au,orig_pts_us,codec_pts_us,software_callbacks\n")
                    for (i in ids.indices) if (ids[i] > 0) out.write("${ids[i]},${pts[i]},${index?.codecPts?.get(i) ?: -1},${index?.count(i) ?: 0}\n")
                }
                val errorRows = index?.errorRows() ?: emptyList()
                val unbound = unboundCallbacks.get()
                File(dir, "callback-errors.csv").bufferedWriter(Charsets.US_ASCII).use { out ->
                    out.write("codec_pts_us,arrival_ns,error_code\n")
                    for (i in 0 until minOf(unbound, 64)) out.write("${unboundPts.get(i)},${unboundArrival.get(i)},4\n")
                    for (e in errorRows) out.write("${e.pts},${e.arrivalNs},${e.code}\n")
                }
                val errorCount = unbound + (index?.errorCount ?: 0)
                File(dir, "terminal.csv").writeText("reason,submitted,outputs,release_ok,finish_ns,origin_ns,callback_errors,callback_error_rows,callback_error_overflow\n${reason.get()},$submitted,${outputs.get()},${if (releaseOk) 1 else 0},${System.nanoTime()},${run.originNs},$errorCount,${minOf(unbound,64)+errorRows.size},${errorCount-minOf(unbound,64)-errorRows.size}\n", Charsets.US_ASCII)
            }.onFailure { reason.set(6) }
            main.removeCallbacks(deadline)
            main.post { if (!isFinishing) finish() }
        }
    }
    companion object {
        private const val KEY = "dev.tvlink.debug.LOCAL_REPLAY_CAPABILITY"
        private const val ORIGINAL_REQUEST = 2492782223314978015L
        private data class Ticket(val nonce: String, val directory: File)
        private val pending = AtomicReference<Ticket?>()
        private val attempted = java.util.concurrent.atomic.AtomicBoolean()
        /** Called by the idle PairActivity only, through a Debug-gated class-name boundary. */
        @JvmStatic fun intent(context: Context, token: String): Intent {
            check(BuildConfig.DEBUG && token.matches(Regex("[0-9a-f]{32}")))
            check(attempted.compareAndSet(false, true)) // No second replay of the same material in this process.
            val claims = File(context.filesDir, "session-core/claims")
            if (!claims.isDirectory) check(claims.mkdirs() || claims.isDirectory)
            check(File(claims, token).mkdir()) // Same one-use namespace as SessionDebug; never log token.
            val nonce = UUID.randomUUID().toString().replace("-", "")
            val directory = LocalReplayRun.directory(File(context.filesDir, "tv-local-replay/runs"), nonce)
            check(pending.compareAndSet(null, Ticket(nonce, directory)))
            return Intent(context, TvLocalReplayActivity::class.java).putExtra(KEY, nonce)
        }
        private fun consume(nonce: String?): File? {
            val ticket = pending.getAndSet(null) ?: return null
            return ticket.directory.takeIf { ticket.nonce == nonce }
        }
    }
}
