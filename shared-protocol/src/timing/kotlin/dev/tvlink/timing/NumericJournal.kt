package dev.tvlink.timing

import dev.tvlink.protocol.AacJournalSchema
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.locks.ReentrantLock

/** Fixed-width v1 timing rows. Producers never wait for another thread or for filesystem I/O. */
internal class NumericJournal(
    stream: Long,
    private val limit: Long,
    capacity: Int = 1024,
    private val aacPieces: Boolean = false,
    onFailure: (Exception) -> Unit,
    open: () -> OutputStream,
) {
    private val lock = ReentrantLock()
    // Sign bit seals AAC admission; low bits count active events, including loss accounting.
    private val aacActive = AtomicLong()
    private val aacSealed = java.util.concurrent.atomic.AtomicBoolean()

    private val rows = LongArray(capacity * WORDS)
    private val contended = AtomicLong()
    private val full = AtomicLong()
    private val capped = AtomicLong()
    private val closed = AtomicLong()
    private val end = AtomicLong(OPEN)
    @Volatile private var failed = false
    private val published = AtomicLong()
    private val drained = AtomicLong()
    private val writer = Thread({
        val batch = LongArray(128 * WORDS)
        try {
            DataOutputStream(BufferedOutputStream(open(), 8192)).use { out ->
                out.writeLong(MAGIC); out.writeLong(1); out.writeLong(stream); out.writeLong(limit)
                var read = 0L
                var finishedAt: Long
                while (true) {
                    finishedAt = end.get()
                    if (finishedAt != OPEN) {
                        // Wait on the writer only, once closed, for any already-admitted producer.
                        while ((aacActive.get() and Long.MAX_VALUE) != 0L)
                            LockSupport.parkNanos(100_000L)
                        lock.lock(); lock.unlock()
                    }
                    val head = (read % capacity).toInt()
                    val n = minOf(published.get() - read, (batch.size / WORDS).toLong(), (capacity - head).toLong()).toInt()
                    if (n == 0) {
                        if (finishedAt != OPEN) break
                        out.flush()
                        LockSupport.parkNanos(20_000_000L)
                        continue
                    }
                    rows.copyInto(batch, 0, head * WORDS, (head + n) * WORDS)
                    read += n
                    drained.set(read)
                    for (i in 0 until n * WORDS) out.writeLong(batch[i])
                }
                out.writeLong(-1); out.writeLong(finishedAt); out.writeLong(read)
                out.writeLong(contended.get()); out.writeLong(full.get()); out.writeLong(capped.get())
                out.writeLong(closed.get()); out.writeLong(0)
            }
        } catch (e: Exception) {
            failed = true
            onFailure(e)
        }
    }, "tvlink-timing-writer").apply { isDaemon = true; start() }

    fun record(kind: Long, ns: Long, id: Long = 0, pts: Long = -1,
               a: Long = 0, b: Long = 0, c: Long = 0, d: Long = 0): Boolean {
        if (failed) return false
        if (end.get() != OPEN) { closed.incrementAndGet(); return false }
        if (!lock.tryLock()) { contended.incrementAndGet(); return false }
        try {
            if (end.get() != OPEN) { closed.incrementAndGet(); return false }
            val count = published.get()
            if (count >= limit) { capped.incrementAndGet(); return false }
            val capacity = rows.size / WORDS
            if (count - drained.get() >= capacity) { full.incrementAndGet(); return false }
            val i = (count % capacity).toInt() * WORDS
            rows[i] = kind; rows[i + 1] = ns; rows[i + 2] = id; rows[i + 3] = pts
            rows[i + 4] = a; rows[i + 5] = b; rows[i + 6] = c; rows[i + 7] = d
            published.set(count + 1)
            return true
        } finally { lock.unlock() }
    }

    /** AAC only: one tryLock for all pieces, with every refused piece counted as a row. */
    fun recordAac(code: Long, ns: Long, sequence: Long, values: LongArray): Boolean {
        require(aacPieces && sequence >= 0 && values.size in 1..12)
        val admitted = aacActive.getAndIncrement()
        try {
            // Calls after the seal are ignored, matching the AAC closed/timer contract.
            if (admitted < 0) return false
            val pieces = ((values.size + 3) / 4).toLong()
            if (failed) { closed.addAndGet(pieces); return false }
            if (!lock.tryLock()) { contended.addAndGet(pieces); return false }
            try {
                val before = published.get()
                AacJournalSchema.emit(code, sequence, values) { kind, id, part, a, b, c, d ->
                    val count = published.get()
                    val capacity = rows.size / WORDS
                    if (count >= limit) { capped.incrementAndGet() }
                    else if (count - drained.get() >= capacity) { full.incrementAndGet() }
                    else {
                        val i = (count % capacity).toInt() * WORDS
                        rows[i] = kind; rows[i + 1] = ns; rows[i + 2] = id; rows[i + 3] = part
                        rows[i + 4] = a; rows[i + 5] = b; rows[i + 6] = c; rows[i + 7] = d
                        published.set(count + 1)
                    }
                }
                return published.get() - before == pieces
            } finally { lock.unlock() }
        } finally { aacActive.decrementAndGet() }
    }

    fun finish(ns: Long) {
        if (aacPieces) {
            if (!aacSealed.compareAndSet(false, true)) return
            aacActive.getAndAdd(Long.MIN_VALUE)
        }
        end.compareAndSet(OPEN, ns)
        LockSupport.unpark(writer)
    }

    internal fun awaitWriter(timeoutMs: Long): Boolean {
        writer.join(timeoutMs)
        return !writer.isAlive
    }

    private companion object {
        const val WORDS = 8
        const val MAGIC = 0x54564c4a4e4c3031L // TVLJNL01
        const val OPEN = Long.MIN_VALUE
    }
}
