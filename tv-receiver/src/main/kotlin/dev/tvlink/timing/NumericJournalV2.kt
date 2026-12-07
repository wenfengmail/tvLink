package dev.tvlink.timing

import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.locks.ReentrantLock

/** TV trace only. Independent producer rings, one writer and one aggregate file budget. */
internal class NumericJournalV2(
    private val limit: Long = ROW_LIMIT,
    capacities: IntArray = intArrayOf(256, 704, 64),
    onFailure: (Exception) -> Unit,
    commit: () -> Unit = {},
    open: () -> OutputStream,
) {
    init {
        require(limit in 1..ROW_LIMIT)
        require(capacities.size == 3 && capacities.all { it in 1..1024 } && capacities.sum() <= 1024)
    }

    private val end = AtomicLong(OPEN)
    private val issued = AtomicLong()
    @Volatile private var failed = false
    private val lanes = Array(capacities.size) { Producer(it, capacities[it]) }
    val receiver get() = lanes[0]
    val owner get() = lanes[1]
    val control get() = lanes[2]

    internal inner class Producer internal constructor(internal val lane: Int, internal val capacity: Int) {
        internal val rows = LongArray(capacity * WORDS)
        // The writer never takes this lock during capture, or while calling the sink. Normally
        // each lane has one caller (the control lane is already serialized by requestLock).
        internal val admission = ReentrantLock()
        internal val published = AtomicLong()
        internal val drained = AtomicLong()
        internal val contention = AtomicLong()
        internal val afterFinish = AtomicLong()
        internal var full = 0L
        internal var capped = 0L

        fun row(kind: Long, ns: Long, frame: Long = 0, pts: Long = -1,
                a: Long = 0, b: Long = 0, c: Long = 0, d: Long = 0): Boolean {
            if (failed) return false
            if (end.get() != OPEN) { afterFinish.incrementAndGet(); return false }
            if (!admission.tryLock()) {
                if (end.get() != OPEN) afterFinish.incrementAndGet() else contention.incrementAndGet()
                return false
            }
            try {
                if (failed) return false
                if (end.get() != OPEN) { afterFinish.incrementAndGet(); return false }
                if (issued.get() >= limit) { capped++; return false }
                val count = published.get()
                if (count - drained.get() >= capacity) { full++; return false }
                if (issued.getAndIncrement() >= limit) { capped++; return false }
                val i = (count % capacity).toInt() * WORDS
                rows[i] = ((count + 1) shl 16) or (lane.toLong() shl 8) or kind
                rows[i + 1] = ns; rows[i + 2] = frame; rows[i + 3] = pts
                rows[i + 4] = a; rows[i + 5] = b; rows[i + 6] = c; rows[i + 7] = d
                // Publish only after all the words are visible. A slot is reusable only after
                // the writer has copied it and published drained (before touching the sink).
                published.set(count + 1)
                return true
            } finally { admission.unlock() }
        }
    }

    private val writer = Thread({
        val batch = LongArray(128 * WORDS)
        try {
            // Close the raw sink, not the buffer: do not retry a partially failed flush on close.
            open().use { sink ->
                val out = DataOutputStream(BufferedOutputStream(sink, 8192))
                out.writeLong(MAGIC); out.writeLong(2); out.writeLong(1); out.writeLong(limit)
                var finishedAt = OPEN
                while (true) {
                    if (finishedAt == OPEN) {
                        finishedAt = end.get()
                        if (finishedAt != OPEN) {
                            // Closing bars new admissions. Wait only on the writer for each
                            // in-flight admission before draining the now-stable producer tails.
                            for (lane in lanes) { lane.admission.lock(); lane.admission.unlock() }
                        }
                    }
                    var work = false
                    for (lane in lanes) {
                        val read = lane.drained.get()
                        val head = (read % lane.capacity).toInt()
                        val n = minOf(lane.published.get() - read, (batch.size / WORDS).toLong(),
                            (lane.capacity - head).toLong()).toInt()
                        if (n == 0) continue
                        work = true
                        lane.rows.copyInto(batch, 0, head * WORDS, (head + n) * WORDS)
                        lane.drained.set(read + n)
                        for (i in 0 until n * WORDS) out.writeLong(batch[i])
                    }
                    if (!work) {
                        if (finishedAt != OPEN) break
                        out.flush()
                        LockSupport.parkNanos(20_000_000L)
                    }
                }
                var written = 0L
                var contended = 0L
                var full = 0L
                var capped = 0L
                var late = 0L
                for (lane in lanes) {
                    val count = lane.drained.get()
                    val contention = lane.contention.get()
                    val afterFinish = lane.afterFinish.get()
                    out.writeLong(-2); out.writeLong(lane.lane.toLong()); out.writeLong(count)
                    out.writeLong(contention); out.writeLong(lane.full); out.writeLong(lane.capped)
                    out.writeLong(afterFinish); out.writeLong(0)
                    written += count; contended += contention; full += lane.full; capped += lane.capped; late += afterFinish
                }
                out.writeLong(-1); out.writeLong(finishedAt); out.writeLong(written)
                out.writeLong(contended); out.writeLong(full); out.writeLong(capped); out.writeLong(late); out.writeLong(0)
                out.flush()
            }
            commit()
        } catch (e: Exception) {
            failed = true
            onFailure(e)
        }
    }, "tvlink-timing-writer").apply { isDaemon = true; start() }

    fun finish(ns: Long) {
        end.compareAndSet(OPEN, ns)
        LockSupport.unpark(writer)
    }

    internal fun awaitWriter(timeoutMs: Long): Boolean {
        require(timeoutMs > 0)
        writer.join(timeoutMs)
        return !writer.isAlive
    }

    companion object {
        private const val WORDS = 8
        private const val MAGIC = 0x54564c4a4e4c3032L // TVLJNL02
        private const val OPEN = Long.MIN_VALUE
        private const val ROW_LIMIT = 131_072L

        fun inDirectory(dir: File, onFailure: (Exception) -> Unit): NumericJournalV2 {
            val partial = File(dir, "timing.v2.bin.part").toPath()
            val complete = File(dir, "timing.v2.bin").toPath()
            return NumericJournalV2(onFailure = onFailure, commit = { Files.move(partial, complete) }) {
                Files.newOutputStream(partial, CREATE_NEW, WRITE)
            }
        }
    }
}
