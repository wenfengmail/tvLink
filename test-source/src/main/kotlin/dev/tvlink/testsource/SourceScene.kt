package dev.tvlink.testsource

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import kotlin.math.sin

/** Original, deterministic synthetic landscape and native-pixel resolution targets. */
internal class SourceScene {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.MONOSPACE }
    private val rowLabels = Array(1000) { "Detail row $it | a8Qq0Mm 67890 /\\" }
    private val landscape = landscape()

    fun draw(canvas: Canvas, run: Long, slot: Long, frameTimeNs: Long) {
        canvas.drawColor(0xff17263b.toInt())
        paint.color = Color.WHITE
        paint.textSize = 48f
        canvas.drawText("RUN $run  FRAME $slot  T=$frameTimeNs ns", 48f, 68f, paint)
        // Two sync blocks + 17 slot bits (LSB first) + parity; run and time are human-readable above.
        for (i in 0..20) {
            val bit = when (i) {
                0, 20 -> true
                1 -> false
                19 -> java.lang.Long.bitCount(slot) % 2 != 0
                else -> ((slot ushr (i - 2)) and 1L) != 0L
            }
            paint.color = if (bit) Color.WHITE else Color.BLACK
            canvas.drawRect(48f + i * 28, 85f, 76f + i * 28, 125f, paint)
        }
        paint.color = Color.WHITE
        for (i in 0..4) {
            paint.textSize = 9f + i * 3
            canvas.drawText("Fine text 0123456789 Il1oO ABC xyz", 48f, 148f + i * 31f, paint)
        }
        for (i in 0 until 360) {
            paint.color = if ((i / (1 + i / 120)) % 2 == 0) Color.WHITE else Color.BLACK
            canvas.drawRect(448f + i, 150f, 449f + i, 290f, paint)
        }
        canvas.save()
        canvas.clipRect(48, 320, 824, 1016)
        val scroll = slot * 9
        repeat(13) { row ->
            val index = scroll / 60 + row
            val y = 320f + row * 60 - scroll % 60
            paint.color = if (index % 2 == 0L) 0xff33587b.toInt() else 0xff263f5a.toInt()
            canvas.drawRect(48f, y, 824f, y + 59, paint)
            paint.color = Color.WHITE
            paint.textSize = 24f
            canvas.drawText(rowLabels[(index % rowLabels.size).toInt()], 68f, y + 38, paint)
        }
        canvas.restore()
        paint.color = Color.WHITE
        // This bitmap's density is NONE: one bitmap pixel is one Canvas pixel.
        canvas.drawBitmap(landscape, 888f, 148f, paint)
        paint.textSize = 15f
        canvas.drawText("Original synthetic texture / native pixels", 888f, 650f, paint)
        canvas.save()
        canvas.clipRect(888, 669, 1872, 1016)
        for (i in 0 until 32) {
            val x = 852f + ((slot * (17 + i % 7) + i * 151) % 1056)
            val y = 640f + ((slot * (11 + i % 13) + i * 97) % 402)
            paint.color = Color.rgb((i * 37 + 96) % 256, (i * 73 + 143) % 256, (i * 89 + 53) % 256)
            canvas.drawRect(x, y, x + 30 + i % 30, y + 38, paint)
        }
        canvas.restore()
    }

    private fun landscape(): Bitmap {
        val w = 984
        val h = 480
        val pixels = IntArray(w * h)
        for (x in 0 until w) {
            val ridge = 229 + (52 * sin(x / 93.0) + 28 * sin(x / 39.0) + 11 * sin(x / 12.0)).toInt()
            for (y in 0 until h) {
                val grain = noise(x, y) / 12
                val cloud = noise(x / 42, y / 18) / 12 + (17 * sin((y + 6 * sin(x / 65.0)) / 17.0)).toInt()
                val fiber = noise(x / 2, y / 5) / 5 + noise(x / 9, y / 13) / 4
                pixels[y * w + x] = when {
                    y < ridge -> rgb(66 + y / 3 + cloud + grain, 117 + y / 3 + cloud, 164 + y / 4 + cloud)
                    y < ridge + 30 -> rgb(100 + fiber, 103 + fiber + grain, 96 + fiber)
                    y < 366 -> rgb(58 + fiber, 78 + fiber + grain, 40 + fiber)
                    else -> rgb(105 + fiber + grain + y % 7, 87 + fiber, 48 + fiber)
                }
            }
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888).apply { density = Bitmap.DENSITY_NONE }
    }

    private fun rgb(r: Int, g: Int, b: Int) = Color.rgb(r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))

    private fun noise(x: Int, y: Int): Int {
        var z = x * 374761393 + y * 668265263
        z = (z xor (z ushr 13)) * 1274126177
        return (z ushr 24) - 128
    }
}
