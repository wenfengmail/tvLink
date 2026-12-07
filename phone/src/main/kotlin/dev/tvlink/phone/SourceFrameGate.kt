package dev.tvlink.phone

/** Only the qualified native source has a same-phone monotonic post boundary.
 * PTS is microseconds; source/receipt/output clocks are System.nanoTime nanoseconds.
 * This proves timestamp eligibility, never capture identity or TV panel presentation.
 */
internal class SourceFrameGate(private val request: Long) {
    enum class Decision { ACCEPT, CLOSED, REQUEST, NO_BOUNDARY, UNITS, BEFORE_POST, AFTER_WINDOW, FUTURE, REVERSED }
    private var active = true
    private var boundary: LongArray? = null
    private var lastPtsNs = -1L
    var rejected = 0L
        private set

    @Synchronized fun bind(id: Long, times: LongArray): Boolean {
        if (!active || id != request || request <= 0 || boundary != null || times.size != 6 || times[0] != 2L) return false
        val (vsync, post, end, receipt) = listOf(times[2], times[3], times[4], times[5])
        if (times[1] !in 0..107_999 || vsync <= 0 || post < vsync || post - vsync > 1_000_000_000L ||
            end <= post || end - post > 1_800_000_000_000L || receipt < post || receipt - post > 1_000_000_000L) return false
        boundary = times.copyOf()
        return true
    }

    @Synchronized fun accept(id: Long, ptsUs: Long, outputNs: Long): Decision {
        val b = boundary
        val decision = when {
            !active -> Decision.CLOSED
            id != request || request <= 0 -> Decision.REQUEST
            b == null -> Decision.NO_BOUNDARY
            ptsUs <= 0 || ptsUs > Long.MAX_VALUE / 1000 || outputNs < b[5] -> Decision.UNITS
            ptsUs * 1000 < b[3] -> Decision.BEFORE_POST
            ptsUs * 1000 >= b[4] -> Decision.AFTER_WINDOW
            ptsUs * 1000 > outputNs -> Decision.FUTURE
            ptsUs * 1000 <= lastPtsNs -> Decision.REVERSED
            else -> Decision.ACCEPT
        }
        if (decision == Decision.ACCEPT) lastPtsNs = ptsUs * 1000 else rejected++
        return decision
    }

    @Synchronized fun close() { active = false; boundary = null }
}
