package dev.tvlink.phone

import android.app.Activity
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.util.Log
import android.view.Display
import android.view.View

/** An owned activity; never produces probe content on the handset display. */
class DisplayMarkerActivity : Activity() {
    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val actual = windowManager.defaultDisplay.displayId
        val expected = intent.getIntExtra("display_id", Display.INVALID_DISPLAY)
        Log.i("TvLinkEnv", "marker actualDisplay=$actual expectedDisplay=$expected")
        if (actual != expected || actual == Display.DEFAULT_DISPLAY || actual == Display.INVALID_DISPLAY) {
            finishAndRemoveTask()
            return
        }
        setContentView(object : View(this) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 66f
            }
            private var frame = 0L

            override fun onDraw(canvas: Canvas) {
                canvas.drawColor(Color.rgb(18, 54, 97))
                canvas.drawText("tvLink owned marker  display=$actual  draw=${++frame}", 56f, 144f, paint)
                postInvalidateOnAnimation()
            }
        })
    }
}
