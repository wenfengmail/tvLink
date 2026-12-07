package dev.tvlink.phone

/** Pure monotonic cadence and terminal gate; no Android, timers or codec capability claims. */
internal object DirectCadence {
    const val DURATION_NS = 10_000_000_000L
    const val SLOTS = 600
    fun slot(startNs: Long, nowNs: Long): Int {
        val delta = nowNs - startNs
        if (delta < 0 || delta >= DURATION_NS) return -1
        return (delta * 60 / 1_000_000_000L).toInt()
    }
    fun deadline(startNs: Long, slot: Int) = startNs + (slot * 1_000_000_000L + 59) / 60
    fun ptsUs(nativeNs: Long) = nativeNs / 1_000L
}

internal class DirectRunGate {
    private var generation = 0L
    private var live: Long? = null
    private var cancelled = false
    @Synchronized fun begin(busy: Boolean): Long? {
        if (busy || live != null) return null
        return (++generation).also { live = it; cancelled = false }
    }
    @Synchronized fun accepts(id: Long) = live == id && !cancelled
    @Synchronized fun cancel(id: Long) { if (live == id) cancelled = true }
    @Synchronized fun finish(id: Long): Boolean {
        if (live != id) return false
        live = null
        return true
    }
}

internal data class DirectInput(val slot: Int, val startNs: Long, val endNs: Long, val ptsUs: Long, val valid: Boolean)
internal data class DirectOutput(val timeNs: Long, val ptsUs: Long, val flags: Int, val bytes: Int)
internal data class DirectMeasurement(
    val startNs: Long, val stopNs: Long, val width: Int, val height: Int,
    val footer: Boolean, val eos: Boolean, val lost: Int, val error: Boolean,
    val inputs: List<DirectInput>, val outputs: List<DirectOutput>
)
internal object DirectSummary {
    /** Strict 60 is a measured 600 unique slots and matched media PTS, with all ten buckets full. */
    fun valid60(m: DirectMeasurement): Boolean {
        if (!m.footer || !m.eos || m.lost != 0 || m.error || m.width != 1920 || m.height != 1080 ||
            m.stopNs - m.startNs < DirectCadence.DURATION_NS) return false
        val valid = m.inputs.filter { it.valid }
        if (valid.size != 600 || valid.map { it.slot }.toSet() != (0 until 600).toSet() ||
            valid.map { it.ptsUs }.toSet().size != 600) return false
        if (valid.any { it.startNs < m.startNs || it.endNs < it.startNs ||
                it.endNs >= m.startNs + DirectCadence.DURATION_NS ||
                it.ptsUs != DirectCadence.ptsUs(it.startNs) ||
                DirectCadence.slot(m.startNs, it.startNs) != it.slot ||
                DirectCadence.slot(m.startNs, it.endNs) != it.slot }) return false
        val frames = m.outputs.filter { it.bytes > 0 && it.flags and 2 == 0 }
        if (frames.size != 600 || frames.map { it.ptsUs }.toSet() != valid.map { it.ptsUs }.toSet()) return false
        return (0 until 10).all { second ->
            valid.count { (it.startNs - m.startNs) / 1_000_000_000L == second.toLong() } == 60 &&
                frames.count { it.timeNs >= m.startNs + second * 1_000_000_000L &&
                    it.timeNs < m.startNs + (second + 1) * 1_000_000_000L } == 60
        }
    }
}
