package dev.tvlink.receiver

import android.util.Log
import android.view.Choreographer

/** Timing streams belong to one Surface generation; none are physical TV observations. */
internal class ReceiverTiming : Choreographer.FrameCallback {
    private val choreographer = Choreographer.getInstance()
    private val runId = System.nanoTime()
    private var lastVsyncNs = 0L
    private var vsyncCount = 0
    private var active = false

    fun start() {
        event("surface_created", "clock=monotonic timeNs=$runId tvEvidence=not_measured")
        active = true
        choreographer.postFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!active) return
        if (frameTimeNanos - runId >= WINDOW_NS || vsyncCount >= MAX_VSYNCS) {
            stop("window_complete")
            return
        }
        val interval = if (lastVsyncNs == 0L) "na" else (frameTimeNanos - lastVsyncNs).toString()
        lastVsyncNs = frameTimeNanos
        event("choreographer", "frameTimeNs=$frameTimeNanos intervalNs=$interval clock=monotonic")
        vsyncCount++
        choreographer.postFrameCallback(this)
    }

    fun stop(reason: String) {
        if (!active) return
        active = false
        choreographer.removeFrameCallback(this)
        event("choreographer_end", "reason=$reason samples=$vsyncCount tvEvidence=not_measured")
    }

    fun event(stage: String, fields: String) {
        Log.i("TvLinkTiming", "run=$runId stage=$stage $fields")
    }

    private companion object {
        const val WINDOW_NS = 5_000_000_000L
        const val MAX_VSYNCS = 600
    }
}
