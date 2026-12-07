package dev.tvlink.testsource

import android.app.Activity
import android.app.ActivityOptions
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** Self-owned private display for source qualification, independent of the product task allowlist. */
internal class SourceLab(private val activity: Activity) {
    private val main = Handler(Looper.getMainLooper())
    private val status = TextView(activity).apply { text = "Local source qualification only; no transport or panel evidence." }
    private var sink: ImageReader? = null
    private var thread: HandlerThread? = null
    private var virtual: VirtualDisplay? = null
    private val expire = Runnable { close(); status.text = "Run window ended. Verify the private source journal." }

    val view = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        addView(status)
        addView(Button(activity).apply { text = "Start private 30-minute source run"; setOnClickListener { start() } })
        addView(Button(activity).apply {
            text = "Stop run"
            setOnClickListener { close(); status.text = "Stopped. A partial run does not qualify." }
        })
    }

    private fun start() {
        if (virtual != null) return
        var stage = 1
        try {
            val owner = HandlerThread("tvlink-source-drain").also { thread = it; it.start() }
            val reader = ImageReader.newInstance(1920, 1080, PixelFormat.RGBA_8888, 2).also { sink = it }
            reader.setOnImageAvailableListener({ current ->
                // Drain only this owned display; do not read or retain pixel planes.
                try { current.acquireLatestImage()?.close() } catch (_: IllegalStateException) { /* Closing. */ }
            }, Handler(owner.looper))
            val manager = activity.getSystemService(DisplayManager::class.java)
            val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
            stage = 2
            val display = if (Build.VERSION.SDK_INT >= 34) {
                manager.createVirtualDisplay(VirtualDisplayConfig.Builder("tvLink source lab", 1920, 1080, 320)
                    .setSurface(reader.surface).setFlags(flags).setRequestedRefreshRate(60f).build())
            } else {
                manager.createVirtualDisplay("tvLink source lab", 1920, 1080, 320, reader.surface, flags)
            }
            virtual = checkNotNull(display)
            val id = display.display.displayId
            check(id > 0)
            val intent = Intent(activity, SourceActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            stage = 3
            activity.startActivity(intent, ActivityOptions.makeBasic().setLaunchDisplayId(id).toBundle())
            main.postDelayed(expire, 1_815_000L)
            status.text = "Private display $id started. Only a complete journal can qualify the source."
        } catch (e: Exception) {
            close()
            status.text = "Private source display unavailable: stage=$stage category=${if (e is SecurityException) "SecurityException" else "Unavailable"}. Shizuku link uses the phone Debug source entry."
        }
    }

    fun close() {
        main.removeCallbacks(expire)
        virtual?.release(); virtual = null
        sink?.close(); sink = null
        thread?.quitSafely(); thread = null
    }
}
