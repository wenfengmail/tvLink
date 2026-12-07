package dev.tvlink.protocol

import java.io.Closeable
import java.util.ArrayDeque

/** Receipt clocks remain local. A source hole resets residual PCM instead of joining unrelated samples. */
class AacSourceFrames : Closeable {
    data class Frame(val ordinal: Long, val sourceSample: Long, val receiptNs: Long, val pcm: ByteArray)
    private val residual = ByteArray(AacFormat.PCM_BYTES)
    private var bytes = 0
    private var expectedSeq = 0L
    private var previousReceipt = -1L
    private var firstSample = 0L
    private var firstReceipt = 0L
    private var ordinal = 0L
    private var closed = false
    var missingSourceSamples = 0L; private set
    var discardedTailSamples = 0L; private set
    val tailSamples get() = bytes / 4
    fun append(pipeSeq: Long, receiptNs: Long, pcm: ByteArray): Frame? {
        check(!closed)
        require(pipeSeq >= expectedSeq && receiptNs >= 0 && receiptNs >= previousReceipt && pcm.size == AudioPcm.FRAME_BYTES)
        if (pipeSeq != expectedSeq) {
            missingSourceSamples = Math.addExact(missingSourceSamples, Math.multiplyExact(pipeSeq - expectedSeq, 480L))
            discardedTailSamples += tailSamples
            residual.fill(0); bytes = 0
        }
        expectedSeq = Math.addExact(pipeSeq, 1)
        previousReceipt = receiptNs
        var offset = 0
        var frame: Frame? = null
        while (offset < pcm.size) {
            if (bytes == 0) {
                firstSample = Math.addExact(Math.multiplyExact(pipeSeq, 480L), offset / 4L)
                firstReceipt = receiptNs
            }
            val take = minOf(pcm.size - offset, residual.size - bytes)
            pcm.copyInto(residual, bytes, offset, offset + take); bytes += take; offset += take
            if (bytes == residual.size) {
                frame = Frame(ordinal++, firstSample, firstReceipt, residual.copyOf())
                residual.fill(0); bytes = 0
            }
        }
        return frame
    }
    override fun close() { if (!closed) discardedTailSamples += tailSamples; closed = true; residual.fill(0); bytes = 0 }
}

/** Three slots include inflight; closing never zeroes bytes still owned by the codec/socket worker. */
class AacTimedQueue(private val clock: () -> Long = System::nanoTime) : Closeable {
    data class Claim(val au: AacFormat.Au, val enqueuedNs: Long)
    private val queue = ArrayDeque<Claim>()
    private var claimed: Claim? = null
    private var closed = false
    var drops = 0L; private set
    var stale = 0L; private set
    var discardedOnClose = 0L; private set
    @Synchronized fun offer(au: AacFormat.Au, ageOriginNs: Long = clock()): Boolean {
        if (closed) return false
        require(au.payload.size in 1..AacFormat.MAX_AU_BYTES)
        if ((clock() - ageOriginNs).let { it < 0 || it >= AudioPcm.MAX_AGE_NS }) { stale++; return false }
        if (queue.size + (if (claimed == null) 0 else 1) >= AacFormat.QUEUE_SLOTS) { drops++; return false }
        queue.addLast(Claim(au.copy(payload = au.payload.copyOf()), ageOriginNs)); return true
    }
    @Synchronized fun claim(): Claim? {
        check(claimed == null)
        if (closed) return null
        while (queue.isNotEmpty()) {
            val item = queue.removeFirst()
            if (!fresh(item)) { stale++; item.au.payload.fill(0); continue }
            claimed = item; return item
        }
        return null
    }
    fun fresh(item: Claim): Boolean = (clock() - item.enqueuedNs).let { it >= 0 && it < AudioPcm.MAX_AGE_NS }
    @Synchronized fun release(item: Claim) { check(claimed === item); item.au.payload.fill(0); claimed = null }
    @Synchronized override fun close() {
        closed = true; discardedOnClose += queue.size; queue.forEach { it.au.payload.fill(0) }; queue.clear()
        // The owner must release a claim in finally, even after cancellation.
    }
}

/** Owner-thread only. Uses actual submitted metadata, never receipt clocks as codec timestamps. */
class PtsAssociation {
    private val pending = LinkedHashMap<Long, AacSourceFrames.Frame>()
    private var lastOrdinal = -1L
    private var lastPts = -1L
    private var lastSubmitted = -1L
    val size get() = pending.size
    val frames get() = pending.values.toList()
    val keys get() = pending.keys.toList()
    fun add(pts: Long, frame: AacSourceFrames.Frame) {
        require(frame.ordinal >= 0 && frame.ordinal > lastSubmitted && frame.sourceSample >= 0 && frame.receiptNs >= 0)
        require(pts == floorPts(frame.ordinal) && !pending.containsKey(pts) && pending.size < 3)
        pending[pts] = frame.copy(pcm = byteArrayOf()); lastSubmitted = frame.ordinal
    }
    fun nearest(pts: Long): Long = keys.minByOrNull { if (pts < 0) it else kotlin.math.abs(it - pts) } ?: -1L
    fun take(pts: Long): AacSourceFrames.Frame? {
        if (pts < 0 || pts <= lastPts) return null
        // Both operands are nonnegative, so ordered subtraction cannot overflow.
        // Match only a unique actual submitted key; never select a nearest/FIFO slot.
        val matches = pending.entries.filter {
            it.key >= 0 && (if (it.key >= pts) it.key - pts else pts - it.key) <= 1L
        }
        if (matches.size != 1) return null
        val entry = matches.single()
        if (entry.value.ordinal <= lastOrdinal) return null
        pending.remove(entry.key); lastOrdinal = entry.value.ordinal; lastPts = pts
        return entry.value
    }
    fun clear() { pending.clear() }
    companion object {
        fun floorPts(ordinal: Long): Long = Math.multiplyExact(Math.multiplyExact(ordinal, 1024L), 1_000_000L) / AacFormat.RATE
        fun roundPts(ordinal: Long): Long = Math.addExact(Math.multiplyExact(Math.multiplyExact(ordinal, 1024L), 1_000_000L), AacFormat.RATE / 2L) / AacFormat.RATE
    }
}
