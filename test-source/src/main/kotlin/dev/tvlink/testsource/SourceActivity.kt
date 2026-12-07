package dev.tvlink.testsource

import android.app.Activity
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import android.view.Choreographer
import android.view.Display
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import dev.tvlink.timing.NumericJournal
import java.io.File

class SourceActivity : Activity() {
    private var pattern: NativePattern? = null
    private var lab: SourceLab? = null
    private var audio: SourceAudioFixture? = null

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val display = windowManager.defaultDisplay
        if (!BuildConfig.DEBUG) {
            setContentView(TextView(this).apply { text = "Source qualification is Debug-only." })
            return
        }
        // Snapshot before NativePattern allocation; observation never decides display eligibility.
        val startup = SourceStartupEvidence.Snapshot(
            SourceStartupEvidence.read { intent.getIntExtra("tvlink_source_display", -1) },
            SourceStartupEvidence.read { display.displayId },
            SourceStartupEvidence.read { if (android.os.Build.VERSION.SDK_INT >= 30) this.display?.displayId else null },
            SourceStartupEvidence.read { if (android.os.Build.VERSION.SDK_INT >= 30) applicationContext.display?.displayId else null },
            SourceStartupEvidence.read { display.mode.modeId },
            SourceStartupEvidence.read { android.os.Process.myUid() },
            SourceStartupEvidence.read { if (intent.extras?.getBinder("tvlink_source_post") != null) 1 else 0 },
            SourceStartupEvidence.read { intent.extras?.getBinder("tvlink_source_post")?.let { if (it.isBinderAlive) 1 else 0 } })
        fun recordStartup(decision: SourceStartupEvidence.Decision, error: SourceStartupEvidence.Error = SourceStartupEvidence.Error.NONE) {
            try {
                if (SourceStartupEvidence.write(filesDir, startup, decision, error) == null)
                    Log.w("TvLinkSource", "source startup evidence unavailable stage=1")
            } catch (_: Exception) { Log.w("TvLinkSource", "source startup evidence unavailable stage=1") }
        }
        if (display.displayId == Display.DEFAULT_DISPLAY) {
            recordStartup(SourceStartupEvidence.Decision.MAIN_LAB)
            setContentView(SourceLab(this).also { lab = it }.view)
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        window.attributes = window.attributes.apply { preferredRefreshRate = 60f }
        val callback = intent.extras?.getBinder("tvlink_source_post")
        val expectedDisplay = intent.getIntExtra("tvlink_source_display", -1)
        if (callback != null && expectedDisplay != display.displayId) {
            recordStartup(SourceStartupEvidence.Decision.DISPLAY_MISMATCH)
            finish(); return
        }
        recordStartup(SourceStartupEvidence.Decision.NATIVE_PATTERN_ATTEMPT)
        try {
            val explicit=BuildConfig.DEBUG && intent.getBooleanExtra("tvlink_debug_audio_fixture",false)
            val ownerAlive=callback?.isBinderAlive==true
            val matchingDisplay=expectedDisplay==display.displayId
            val privateDisplay=(display.flags and Display.FLAG_PRIVATE)!=0
            val phonePackageVisible=try {
                packageManager.getApplicationInfo("dev.tvlink.phone",0)
                true
            } catch (_: android.content.pm.PackageManager.NameNotFoundException) { false }
            val signatureCode=packageManager.checkSignatures(packageName,"dev.tvlink.phone")
            val sameSignature=signatureCode==android.content.pm.PackageManager.SIGNATURE_MATCH
            Log.i("TvLinkSourceAudio","stage=1 signatureCode=$signatureCode phonePackageVisible=${if(phonePackageVisible) 1 else 0}")
            val requested=AudioFixturePolicy.requested(explicit,ownerAlive,matchingDisplay,privateDisplay,sameSignature)
            Log.i("TvLinkSourceAudio","stage=1 fixtureRequested=${if(requested) 1 else 0} explicit=${if(explicit) 1 else 0} owner=${if(ownerAlive) 1 else 0} display=${if(matchingDisplay) 1 else 0} private=${if(privateDisplay) 1 else 0} signature=${if(sameSignature) 1 else 0}")
            if(requested) audio=SourceAudioFixture(checkNotNull(callback))
            setContentView(NativePattern(this, callback).also { pattern = it })
        }
        catch (e: Exception) {
            Log.w("TvLinkSource", "source allocation failed stage=1 decision=${SourceStartupEvidence.Decision.SOURCE_ALLOCATION_FAILED.code} error=${SourceStartupEvidence.error(e).code}")
            finish()
        }
    }

    internal fun startAudioAfterPreparation() { audio?.start() }

    override fun onResume() {
        super.onResume()
        pattern?.resume()
    }

    override fun onPause() {
        audio?.close();pattern?.pause()
        super.onPause()
    }

    override fun onStop() {
        pattern?.activityStop()
        super.onStop()
    }

    override fun onDestroy() {
        audio?.close();pattern?.destroy()
        lab?.close()
        super.onDestroy()
    }
}

private class NativePattern(private val activity: Activity, private val callback: IBinder?) : SurfaceView(activity),
    SurfaceHolder.Callback, Choreographer.FrameCallback {
    private val choreographer = Choreographer.getInstance()
    private val scene = SourceScene()
    private val lifecycle = SourceLifecycle()
    private val preflight = SourcePreflight()
    private var preparation: NumericJournal? = null
    private var preparationAttempt = 0L
    private var lastPreparationPostNs = -1L
    private val preparationLabel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 48f; typeface = Typeface.MONOSPACE
    }
    private val ownerHandler = Handler(Looper.getMainLooper())
    private var lastOwnerCallbackNs = 0L
    private val ownerDeath = IBinder.DeathRecipient { ownerHandler.post { if (active) stop(7) } }
    private var deathLinked = false
    private val ownerWatchdog = object : Runnable {
        override fun run() {
            if (!active) return
            if (System.nanoTime() - lastOwnerCallbackNs >= SourcePreflight.PREPARATION_NS || callback?.isBinderAlive == false) {
                stop(7); return
            }
            ownerHandler.postDelayed(this, 250)
        }
    }
    private var active = false
    private var journal: NumericJournal? = null
    private var cadence: SourceCadence? = null
    private var run = 0L
    private var displayId = activity.intent.getIntExtra("tvlink_source_display", -1)
    private var modeId = -1
    private var nextCheckNs = 0L
    private val posts = SourcePosts()
    private var callbackSent = false
    private val allocation = SourceRunStore.create(activity.filesDir)
    private var directory: File? = allocation.directory
    private var lastPostNs = 0L
    private var lastSlot = -1L
    private var nextHeartbeatNs = 0L
    @Volatile private var lifecycleEvidenceFailed = false

    init { run = allocation.number; holder.addCallback(this) }

    fun resume() { lifecycle.resume(); event(1); startIfReady() }
    fun pause() { event(2); stop(2) }
    fun activityStop() { event(3); stop(5) }
    fun destroy() { event(11); stop(6) }
    override fun surfaceCreated(holder: SurfaceHolder) { lifecycle.surfaceCreated(); event(4) }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        event(6)
        if (active && !native(width, height)) stop(3)
        startIfReady()
    }
    override fun surfaceDestroyed(holder: SurfaceHolder) { event(5); stop(3) }

    // Only fixed enum/numeric own-source data. Append-only even after the source journal seals.
    private fun event(kind: Int, reason: Long = 0) {
        try {
            val target = display
            val mode = target?.mode
            File(checkNotNull(directory), "lifecycle.v1.csv").appendText(
                "${System.nanoTime()},$kind,${target?.displayId ?: -1},${holder.surfaceFrame.width()},${holder.surfaceFrame.height()}," +
                    "${mode?.physicalWidth ?: -1},${mode?.physicalHeight ?: -1},${((mode?.refreshRate ?: -1f) * 1000).toInt()}," +
                    "${target?.state ?: -1},${if (holder.surface.isValid) 1 else 0},${posts.valid},$reason\n")
        } catch (_: Exception) {
            lifecycleEvidenceFailed = true
            Log.w("TvLinkSource", "source lifecycle evidence failed stage=5")
        }
    }

    private fun notifyLifecycle(reason: Int) {
        val destination = callback ?: return
        val data = Parcel.obtain()
        try {
            data.writeInterfaceToken("dev.tvlink.source.LIFECYCLE.v1")
            data.writeInt(displayId); data.writeInt(reason)
            data.writeLong(lastSlot); data.writeLong(posts.valid); data.writeLong(lastPostNs)
            check(destination.transact(IBinder.FIRST_CALL_TRANSACTION + 1, data, null, IBinder.FLAG_ONEWAY))
        } finally { data.recycle() }
    }

    private fun startIfReady() {
        if (!holder.surface.isValid || !native(holder.surfaceFrame.width(), holder.surfaceFrame.height())) return
        val display = display ?: return
        val mode = display.mode
        if (!lifecycle.start()) return
        displayId = display.displayId
        modeId = mode.modeId
        run = allocation.number
        val directory = allocation.directory
        event(7)
        status("STARTING", 0)
        preparation = NumericJournal(20, 1024, onFailure = {
            lifecycleEvidenceFailed = true
            ownerHandler.post { if (active) stop(7) }
        }) {
            val file = File(directory, "preflight.v1.bin")
            check(file.createNewFile()); file.outputStream()
        }
        active = true
        val now = System.nanoTime()
        val qualified = qualified()
        val began = preflight.start(run, now, qualified)
        if (preparation?.record(1, now, run, preflight.deadlineNs, SourcePreflight.PREPARATION_NS,
                displayId.toLong(), WIDTH.toLong(), HEIGHT.toLong()) != true || !began || lifecycleEvidenceFailed) {
            stop(if (lifecycleEvidenceFailed) 7 else 3); return
        }
        event(12)
        status("PREPARING", 0)
        try {
            callback?.linkToDeath(ownerDeath, 0)
            deathLinked = callback != null
        } catch (_: Exception) { stop(7); return }
        lastOwnerCallbackNs = now
        ownerHandler.postDelayed(ownerWatchdog, 250)
        choreographer.postFrameCallback(this)
    }

    private fun qualified(): Boolean {
        val target = display ?: return false
        val mode = target.mode
        return lifecycle.resumed && lifecycle.surface && target.displayId == displayId && displayId > 0 &&
            target.state == Display.STATE_ON && mode.modeId == modeId &&
            SourcePreflight.native60(target.displayId, mode.physicalWidth, mode.physicalHeight, mode.refreshRate,
                holder.surfaceFrame.width(), holder.surfaceFrame.height(), width, height) && holder.surface.isValid &&
            callback?.isBinderAlive != false
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!active) return
        val now = System.nanoTime()
        lastOwnerCallbackNs = now
        val action = preflight.frame(run, frameTimeNanos, now, qualified())
        if (action == SourcePreflight.Action.STOP || lifecycleEvidenceFailed) { stop(if (lifecycleEvidenceFailed) 7 else 3); return }
        val trace = if (preflight.phase == SourcePreflight.Phase.FORMAL) journal else preparation
        if (now >= nextCheckNs) {
            nextCheckNs = now + SourceCadence.SECOND_NS
            val target = display
            val mode = target?.mode
            if (trace?.record(3, now, target?.displayId?.toLong() ?: -1, ((mode?.refreshRate ?: -1f) * 1000).toLong(),
                    mode?.physicalWidth?.toLong() ?: -1, mode?.physicalHeight?.toLong() ?: -1,
                    mode?.modeId?.toLong() ?: -1, target?.state?.toLong() ?: -1) != true) { stop(7); return }
        }
        when (action) {
            SourcePreflight.Action.PREPARE -> {
                val drawNow = System.nanoTime()
                when (SourcePreparationGuard.decide(preflight.startNs, preflight.deadlineNs,
                        now, drawNow, preflight.preparedPosts, qualified())) {
                    SourcePreparationGuard.Decision.STOP -> { stop(3); return }
                    SourcePreparationGuard.Decision.SKIP -> {
                        // Numeric skip only: no draw/post, no prepared denominator or rewritten vsync.
                        if (preparation?.record(11, drawNow, run, frameTimeNanos, preflight.deadlineNs,
                                preflight.preparedPosts, SourcePreparationGuard.FRAME_BUDGET_NS) != true) {
                            stop(7); return
                        }
                    }
                    SourcePreparationGuard.Decision.DRAW -> {
                        if (!post(108_000 + preparationAttempt++, frameTimeNanos, checkNotNull(preparation), true)) {
                            stop(if (lifecycleEvidenceFailed) 7 else 4); return
                        }
                    }
                }
            }
            SourcePreflight.Action.FIRST_FORMAL -> {
                // The deadline callback is retained separately; this is a subsequent real callback.
                if (preparation?.record(8, now, run, frameTimeNanos, preflight.deadlineNs,
                        preflight.preparedPosts, lastPreparationPostNs) != true) { stop(7); return }
                event(13)
                journal = NumericJournal(2, 112_000, onFailure = {
                    lifecycleEvidenceFailed = true
                    ownerHandler.post { if (active) stop(7) }
                }) {
                    val file = File(checkNotNull(directory), "source.v1.bin")
                    check(file.createNewFile()); file.outputStream()
                }
                if (!post(0, frameTimeNanos, checkNotNull(journal))) { stop(if (lifecycleEvidenceFailed) 7 else 4); return }
                (activity as? SourceActivity)?.startAudioAfterPreparation()
            }
            SourcePreflight.Action.FORMAL -> {
                val clock = checkNotNull(cadence)
                if (now >= clock.endNs || frameTimeNanos >= clock.endNs) { stop(1); return }
                val slot = clock.next(frameTimeNanos)
                if (slot >= 0 && !post(slot, frameTimeNanos, checkNotNull(journal))) {
                    stop(if (lifecycleEvidenceFailed) 7 else 4); return
                }
            }
            else -> if (preflight.phase != SourcePreflight.Phase.FORMAL && preparation?.record(7, now, run, frameTimeNanos, preflight.deadlineNs,
                    preflight.preparedPosts, preflight.phase.ordinal.toLong()) != true) { stop(7); return }
        }
        choreographer.postFrameCallback(this)
    }

    private fun post(slot: Long, vsync: Long, trace: NumericJournal, preparing: Boolean = false): Boolean {
        val start = System.nanoTime()
        return try {
            if (preparing) check(trace.record(6, start, slot, vsync))
            val canvas = holder.lockHardwareCanvas()
            var postStart: Long
            var postedAt = -1L
            try {
                if (preparing) check(trace.record(10, System.nanoTime(), slot, vsync,
                    canvas.width.toLong(), canvas.height.toLong(), if (canvas.isHardwareAccelerated) 1 else 0))
                check(canvas.isHardwareAccelerated && native(canvas.width, canvas.height))
                scene.draw(canvas, run, slot, vsync)
                if (preparing) {
                    // Same scene, font sizes, Bitmap and hardware draw path, with explicit preparation identity.
                    canvas.drawRect(0f, 0f, WIDTH.toFloat(), 80f, Paint().apply { color = Color.BLACK })
                    canvas.drawText("PREPARING 1000ms 0123456789", 48f, 68f, preparationLabel)
                }
            } finally {
                postStart = System.nanoTime()
                holder.unlockCanvasAndPost(canvas)
                postedAt = System.nanoTime()
                if (preparing) {
                    val gap = if (lastPreparationPostNs < 0) -1 else postedAt - lastPreparationPostNs
                    // Retain every successful unlock/post, including invalid Canvas/draw and deadline overrun.
                    val recorded = trace.record(2, postedAt, slot, vsync, start, postStart, gap, postedAt - vsync)
                    lastPreparationPostNs = postedAt
                    check(recorded)
                }
            }
            if (preparing) {
                check(preflight.preparedPost(vsync, postedAt, qualified()))
                return !lifecycleEvidenceFailed
            }
            if (cadence == null) {
                check(preflight.beginFormal(run, vsync, postedAt, qualified()))
                val clock = SourceCadence(vsync)
                // slot0 属于所选真实 vsync；晚 post 保留其时间，不用 post 重算槽。
                check(clock.next(vsync) == 0L)
                cadence = clock
                check(trace.record(1, clock.originNs, run, clock.endNs, displayId.toLong(), WIDTH.toLong(), HEIGHT.toLong(), 60))
                check(preparation?.record(9, postedAt, run, vsync, clock.originNs, clock.endNs, preflight.preparedPosts) == true)
                preparation?.finish(postedAt)
                preparation = null
            }
            check(qualified() && postedAt < checkNotNull(cadence).endNs)
            check(posts.accept(slot, true, WIDTH, HEIGHT, true))
            val recorded = trace.record(2, postedAt, slot, vsync, start, postStart, WIDTH.toLong(), HEIGHT.toLong())
            if (!recorded) return false
            lastSlot = slot; lastPostNs = postedAt
            if (!callbackSent && callback != null) {
                val data = Parcel.obtain()
                try {
                    data.writeInterfaceToken("dev.tvlink.source.FIRST_NATIVE_POST.v2")
                    data.writeInt(displayId); data.writeInt(WIDTH); data.writeInt(HEIGHT)
                    data.writeInt((display!!.mode.refreshRate * 1000).toInt())
                    data.writeLong(slot); data.writeLong(vsync); data.writeLong(postedAt)
                    data.writeLong(checkNotNull(cadence).endNs)
                    check(callback.transact(IBinder.FIRST_CALL_TRANSACTION, data, null, IBinder.FLAG_ONEWAY))
                    callbackSent = true
                    event(8)
                    status("NATIVE_POST", 0)
                    nextHeartbeatNs = postedAt + 250_000_000L
                } finally { data.recycle() }
            }
            if (callbackSent && postedAt >= nextHeartbeatNs) {
                nextHeartbeatNs = postedAt + 250_000_000L
                notifyLifecycle(0)
                event(9)
            }
            !lifecycleEvidenceFailed
        } catch (e: Exception) {
            trace.record(5, System.nanoTime(), slot, vsync, start)
            Log.w("TvLinkSource", "native post failed stage=4")
            false
        }
    }

    private fun stop(reason: Long) {
        if (!lifecycle.terminate(reason.toInt())) return
        active = false
        preflight.terminate()
        ownerHandler.removeCallbacks(ownerWatchdog)
        if (deathLinked) { callback?.unlinkToDeath(ownerDeath, 0); deathLinked = false }
        event(10, reason)
        try { notifyLifecycle(reason.toInt()) } catch (_: Exception) {
            Log.w("TvLinkSource", "source terminal callback failed stage=6")
        }
        choreographer.removeFrameCallback(this)
        val now = System.nanoTime()
        preparation?.record(4, now, run, preflight.deadlineNs, reason, preflight.preparedPosts,
            preparationAttempt, lastPreparationPostNs)
        preparation?.finish(now)
        preparation = null
        journal?.record(4, now, run, cadence?.endNs ?: -1, reason, posts.valid, if (reason == 1L) 108_000L - posts.valid else -1L)
        journal?.finish(now)
        journal = null
        status(if (reason == 1L) "ENDED_WINDOW" else "PARTIAL", reason)
        activity.finish()
    }

    private fun status(state: String, reason: Long) {
        try {
            File(checkNotNull(directory), "status.txt").writeText(
                "state=$state\nrun=$run\ndisplay=$displayId\nwidth=1920\nheight=1080\nrequested_hz=60\nduration_seconds=1800\npreparation_ms=1000\npreparation_start_ns=${preflight.startNs}\npreparation_deadline_ns=${preflight.deadlineNs}\npreparation_attempts=$preparationAttempt\npreparation_posts=${preflight.preparedPosts}\nformal_origin_ns=${preflight.originNs}\nvalid_posts=${posts.valid}\nreason=$reason\n")
        } catch (_: Exception) { Log.w("TvLinkSource", "source status write failed stage=2") }
    }

    private fun native(w: Int, h: Int) = w == WIDTH && h == HEIGHT

    private companion object {
        const val WIDTH = 1920
        const val HEIGHT = 1080
    }
}
