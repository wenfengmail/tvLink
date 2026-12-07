package dev.tvlink.testsource

/** One attempt per nearest 60 Hz slot; missed slots are never caught up or renumbered. */
internal class SourceCadence(val originNs: Long, val durationSeconds: Int = 1800) {
    val endNs = originNs + durationSeconds * SECOND_NS
    private val slots = durationSeconds * 60L
    private var attempted = -1L

    fun next(vsyncNs: Long): Long {
        if (vsyncNs < originNs || vsyncNs >= endNs) return -1
        val slot = ((vsyncNs - originNs) * 60 + SECOND_NS / 2) / SECOND_NS
        if (slot <= attempted || slot >= slots) return -1
        attempted = slot
        return slot
    }

    companion object { const val SECOND_NS = 1_000_000_000L }
}
