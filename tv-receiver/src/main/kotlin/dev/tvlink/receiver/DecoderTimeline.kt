package dev.tvlink.receiver

import android.content.Context
import android.hardware.display.DisplayManager
import android.util.Log
import dev.tvlink.timing.NumericJournalV2
import java.io.File

/** Recent exact PTS matches on the codec owner only. The raw input rows permit a full offline join. */
internal class DecoderPts(private val request: Long, capacity: Int = 256) {
    private val frames = LongArray(capacity)
    private val pts = LongArray(capacity)
    private val callbacks = LongArray(capacity)
    private var next = 0

    fun queued(id: Long, ptsUs: Long): Long {
        val unresolved = if (callbacks[next] == 0L) frames[next] else 0L
        frames[next] = id; pts[next] = ptsUs; callbacks[next] = 0
        next = (next + 1) % frames.size
        return unresolved
    }

    fun find(owner: Long, ptsUs: Long, rendered: Boolean = false): Long {
        if (owner != request) return OLD_REQUEST
        var match = -1
        for (i in frames.indices) {
            if (frames[i] == 0L || pts[i] != ptsUs) continue
            if (match >= 0) return AMBIGUOUS
            match = i
        }
        if (match < 0) return MISSING
        if (rendered) callbacks[match]++
        return frames[match]
    }

    fun renderedCount(id: Long): Long {
        if (id <= 0) return 0
        for (i in frames.indices) if (frames[i] == id) return callbacks[i]
        return 0
    }

    companion object {
        const val MISSING = 0L
        const val AMBIGUOUS = -1L
        const val OLD_REQUEST = -2L
    }
}

internal data class SurfaceGeometry(val generation: Long = 0, val width: Int = 0, val height: Int = 0)

internal class DecoderTimeline private constructor(private val journal: NumericJournalV2, request: Long) {
    val map = DecoderPts(request)
    val receiver = journal.receiver
    val owner = journal.owner
    val control = journal.control

    fun display(context: Context, geometry: SurfaceGeometry, valid: Boolean) {
        val now = System.nanoTime()
        receiver.row(SURFACE, now, a = geometry.width.toLong(), b = geometry.height.toLong(),
            c = geometry.generation, d = if (valid) 1 else 0)
        runCatching {
            val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(0)
            val mode = display?.mode
            receiver.row(DISPLAY, now, mode?.modeId?.toLong() ?: -1, mode?.let { (it.refreshRate * 1000).toLong() } ?: -1,
                mode?.physicalWidth?.toLong() ?: -1, mode?.physicalHeight?.toLong() ?: -1,
                display?.state?.toLong() ?: -1, display?.displayId?.toLong() ?: -1)
        }.onFailure { receiver.row(DISPLAY, now, -1, -1, -1, -1, -1, -1) }
    }

    fun finish() = journal.finish(System.nanoTime())

    companion object {
        const val BEGIN = 1L
        const val RX = 2L
        const val OFFER = 3L
        const val OWNER_WAKE = 4L
        const val INPUT_CALLBACK = 5L
        const val CLAIM = 6L
        const val QUEUE_BEGIN = 7L
        const val QUEUE_END = 8L
        const val SUBMIT_END = 9L
        const val OUTPUT_CALLBACK = 10L
        const val RELEASE_BEGIN = 11L
        const val RELEASE_END = 12L
        const val RENDERED = 13L
        const val STOP = 14L
        const val SURFACE = 15L
        const val DISPLAY = 16L
        const val FORMAT = 17L
        const val UNRESOLVED_EVICTION = 18L
        const val OWNER_RELEASE_END = 19L

        // Called before the product wall is ready, only on the authenticated diagnostic pair.
        fun reserve(files: File, requiredSlot: Int? = null): File? = runCatching {
            val root = File(files, "probe008")
            val slot = File(root, "arm").inputStream().use {
                val value = it.read()
                if (it.read() != -1) return null
                when (value) { '1'.code -> 1; '2'.code -> 2; else -> return null }
            }
            if (requiredSlot != null && slot != requiredSlot) return null
            File(root, "tv-$slot").takeIf { it.mkdir() }
        }.getOrNull()

        fun open(dir: File, sessionTag: String, request: Long): DecoderTimeline? = runCatching {
            val tag = java.lang.Long.parseUnsignedLong(sessionTag, 16)
            val journal = NumericJournalV2.inDirectory(dir) {
                Log.w("TvLinkTiming", "journal v2 writer failed: ${it.javaClass.simpleName}")
            }
            DecoderTimeline(journal, request).also {
                it.receiver.row(BEGIN, System.nanoTime(), request, tag)
            }
        }.onFailure { Log.w("TvLinkTiming", "journal v2 initialization failed: ${it.javaClass.simpleName}") }.getOrNull()
    }
}
