package dev.tvlink.receiver

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** Single-use lifetime and original absolute PTS schedule. No catch-up skipping or origin reset. */
internal class LocalReplayRun {
    private val started = AtomicBoolean()
    private val stopped = AtomicBoolean()
    @Volatile var originNs = 0L
        private set
    private var ptsRequest = 0L
    var firstOriginalPtsUs = -1L
        private set
    val tvOriginUs get() = originNs / 1000L
    private var lastId = 0L
    private var lastPts = -1L
    fun start(now: Long) { check(now > 0 && !stopped.get() && started.compareAndSet(false, true)); originNs = now }
    fun bindPts(request: Long, firstPts: Long) {
        check(current() && ptsRequest == 0L)
        require(request > 0 && firstPts >= 0 && tvOriginUs > 0)
        ptsRequest = request; firstOriginalPtsUs = firstPts
    }
    fun codecPts(request: Long, id: Long, originalPts: Long): Long {
        try {
            check(current() && ptsRequest > 0 && request == ptsRequest)
            require(id > lastId && originalPts > lastPts && originalPts >= firstOriginalPtsUs)
            if (lastId == 0L) require(originalPts == firstOriginalPtsUs)
            val mapped = Math.addExact(tvOriginUs, Math.subtractExact(originalPts, firstOriginalPtsUs))
            lastId = id; lastPts = originalPts
            return mapped
        } catch (e: Exception) { stop(); throw e }
    }
    fun current() = started.get() && !stopped.get()
    fun stop() { stopped.set(true) }
    fun due(relativeNs: Long): Long { check(current()); require(relativeNs in 0 until 60_000_000_000L); return Math.addExact(originNs, relativeNs) }
    fun lateness(due: Long, now: Long) = Math.subtractExact(now, due).coerceAtLeast(0)
    fun validSubmission(due: Long, begin: Long, end: Long, queued: Boolean) =
        current() && queued && begin >= due && end >= begin && lateness(due, begin) < 100_000_000L &&
            end - begin < 200_000_000L && end - originNs < 63_000_000_000L
    companion object {
        fun directory(base: File, name: String): File {
            require(name.matches(Regex("[0-9a-f]{32}")))
            if (!base.isDirectory) check(base.mkdirs() || base.isDirectory)
            return File(base, name).also { check(it.mkdir()) }
        }
    }
}

/** Explicit per-AU callback join. Bounded error journal includes unknown, stale and duplicate callbacks. */
internal class LocalReplayCallbackIndex(val ids: LongArray, val originals: LongArray,
    firstOriginal: Long, tvOriginUs: Long
) {
    val codecPts = LongArray(ids.size)
    private val counts = IntArray(ids.size)
    data class Error(val pts: Long, val arrivalNs: Long, val code: Int)
    private val errors = ArrayList<Error>(64)
    var errorCount = 0
        private set
    init {
        require(ids.isNotEmpty() && ids.size == originals.size && firstOriginal >= 0 && tvOriginUs > 0)
        for (i in ids.indices) {
            require(ids[i] > 0 && originals[i] >= firstOriginal)
            if (i == 0) require(originals[i] == firstOriginal)
            else require(ids[i] > ids[i-1] && originals[i] > originals[i-1])
            codecPts[i] = Math.addExact(tvOriginUs, Math.subtractExact(originals[i], firstOriginal))
        }
    }
    @Synchronized fun record(pts: Long, arrivalNs: Long, active: Boolean): Boolean {
        val i = java.util.Arrays.binarySearch(codecPts, pts)
        val code = when { !active -> 2; i < 0 || pts < 0 -> 1; counts[i] > 0 -> 3; else -> 0 }
        if (i >= 0) counts[i]++
        if (code == 0) return true
        errorCount++
        if (errors.size < 64) errors.add(Error(pts, arrivalNs, code))
        return false
    }
    @Synchronized fun count(i: Int) = counts[i]
    @Synchronized fun errorRows() = errors.toList()
}
