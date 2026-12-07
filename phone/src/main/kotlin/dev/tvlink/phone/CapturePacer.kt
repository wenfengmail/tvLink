package dev.tvlink.phone

/** One latest real texture, one timer, no catch-up swaps and no synthetic PTS.
 * Times are monotonic ns. Integer 60Hz slots avoid accumulating truncation drift.
 */
internal class CapturePacer(private val request: Long) {
    data class Candidate(val sequence: Long, val timestampNs: Long)
    private var active = request > 0
    private var origin = -1L
    private var clock = -1L
    private var next = 0L
    private var lastTimestamp = 0L
    private var lastSequence = 0L
    private var pending: Candidate? = null
    private var scheduled = false
    var replaced = 0L; private set
    var rejected = 0L; private set
    var submitted = 0L; private set
    var cancelledCandidates = 0L; private set
    var discarded = 0L; private set

    @Synchronized fun offer(id: Long, sequence: Long, timestampNs: Long, nowNs: Long): Boolean {
        if (!active || id != request || sequence <= lastSequence || timestampNs <= 0 ||
            timestampNs / 1000 <= lastTimestamp / 1000 || timestampNs > nowNs || !advance(nowNs)) {
            rejected++; return false
        }
        if (origin < 0) { origin = nowNs; next = nowNs }
        if (pending != null) replaced++
        pending = Candidate(sequence, timestampNs)
        lastTimestamp = timestampNs; lastSequence = sequence
        return true
    }

    /** Reserve exactly one delayed message. Updates can replace its texture, never add timers. */
    @Synchronized fun schedule(nowNs: Long): Long? {
        if (!active || !advance(nowNs) || pending == null || scheduled) return null
        scheduled = true
        return maxOf(nowNs, next)
    }

    @Synchronized fun tick(id: Long, nowNs: Long): Candidate? {
        if (!scheduled) return null
        scheduled = false
        if (!active || id != request || !advance(nowNs) || nowNs < next) return null
        val candidate = pending ?: return null
        val elapsed = nowNs - origin
        val seconds = elapsed / SECOND
        val slot = (elapsed % SECOND) * 60 / SECOND + 1
        // Ceil to ns: the next slot is strictly after now, including exact clock boundaries.
        val remainder = (slot * SECOND + 59) / 60
        val whole = seconds * SECOND
        if (whole > Long.MAX_VALUE - remainder) { cancel(); return null }
        val offset = whole + remainder
        if (origin > Long.MAX_VALUE - offset) { cancel(); return null }
        next = origin + offset
        pending = null
        submitted++
        return candidate
    }

    /** A rejected latch overwrote the GL texture: never submit a pending older PTS with it. */
    @Synchronized fun discard() {
        if (pending != null) discarded++
        pending = null
    }

    private fun advance(nowNs: Long): Boolean {
        if (nowNs < 0 || nowNs < clock) { cancel(); return false }
        clock = nowNs
        return true
    }

    @Synchronized fun cancel() {
        if (pending != null) cancelledCandidates++
        active = false; pending = null; scheduled = false
    }

    companion object { private const val SECOND = 1_000_000_000L }
}
