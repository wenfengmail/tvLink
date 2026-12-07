package dev.tvlink.phone

import android.app.Activity
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.util.Log
import android.view.MotionEvent
import android.view.View

class LifecycleMarkerActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val actual = display?.displayId ?: -1
        val expected = intent.getIntExtra("expected_display", -1)
        if (actual < 0 || actual != expected) {
            Log.e(LIFECYCLE_TAG, "DIAGNOSTIC_ONLY wrongDisplay expected=$expected actual=$actual task=$taskId")
            finish()
            return
        }
        Log.i(LIFECYCLE_TAG, "DIAGNOSTIC_ONLY marker display=$actual task=$taskId")
        setContentView(object : View(this) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 52f }
            private var sequence = 0L
            private var pressed = false

            override fun onDraw(canvas: Canvas) {
                canvas.drawColor(if (actual == 0) Color.rgb(85, 24, 137) else if (pressed) Color.rgb(140, 64, 36) else Color.rgb(22, 122, 58))
                canvas.drawText("DIAGNOSTIC_ONLY  task=$taskId  display=$actual  frame=${++sequence}", 50f, 150f, paint)
                if (actual > 0) postInvalidateDelayed(100)
            }

            override fun onTouchEvent(event: MotionEvent): Boolean {
                if (actual > 0 && event.actionMasked != MotionEvent.ACTION_MOVE) {
                    pressed = event.actionMasked == MotionEvent.ACTION_DOWN
                    Log.i(LIFECYCLE_TAG, "DIAGNOSTIC_ONLY markerInput display=$actual task=$taskId action=${MotionEvent.actionToString(event.actionMasked)}")
                    invalidate()
                }
                return true
            }
        })
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        Log.e(LIFECYCLE_TAG, "DIAGNOSTIC_ONLY unexpectedMarkerReuse task=$taskId")
    }
}

internal const val LIFECYCLE_TAG = "TvLinkLifecycle"
