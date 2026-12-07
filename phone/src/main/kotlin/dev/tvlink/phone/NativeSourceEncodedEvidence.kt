package dev.tvlink.phone

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray
import java.util.concurrent.locks.LockSupport

/** Debug own-source AVC original only. Producers never wait for IO, locks or this writer.
 * Byte arrays are the existing immutable codec copies. Retention includes the in-flight record.
 * No Binder, socket, owner, session callback or third-party payload is retained here.
 */
internal class NativeSourceEncodedEvidence(
    files: File,
    private val request: Long,
    private val captureName: String,
    private val startNs: Long,
    boundary: LongArray,
    private val limits: Limits = Limits(),
    private val clock: () -> Long = System::nanoTime,
    private val openForTest: (() -> OutputStream)? = null,
) : Closeable {
    data class Limits(val windowNs: Long = 60_000_000_000L, val fileBytes: Long = 96L * 1024 * 1024,
                      val accessUnits: Int = 8192, val queueBytes: Int = 2 * 1024 * 1024, val entries: Int = 32) {
        init {
            require(windowNs in 1..60_000_000_000L && fileBytes in 1024..96L * 1024 * 1024)
            require(accessUnits in 1..8192 && queueBytes in 1..2 * 1024 * 1024 && entries in 1..32)
        }
    }
    private data class Record(val frame: Long, val pts: Long, val flags: Int, val kind: Int,
                              val ns: Long, val bytes: ByteArray, val second: ByteArray? = null) {
        val size: Int get() = bytes.size + (second?.size ?: 0) + if (second == null) 40 else 12
    }
    private val boundary = boundary.copyOf()
    private val uuid = UUID.randomUUID().toString()
    val directory = File(files, "source-encoded/run-$uuid")
    // One encoder thread publishes; only the writer reads/removes slots. A slot remains
    // occupied through IO, so dequeue never releases either capacity bound early.
    private val queue = AtomicReferenceArray<Record>(limits.entries)
    private val producer = AtomicReference<Thread>()
    private val admission = AtomicLong()
    private val releasedEntries = AtomicLong()
    private val releasedBytes = AtomicLong()
    private var publishedEntries = 0L
    private var publishedBytes = 0L
    @Volatile private var producerViolation = false
    private val end = AtomicLong(0)
    private val loss = AtomicLong()
    @Volatile private var peakBytes = 0
    @Volatile private var peakEntries = 0
    @Volatile private var acceptedCount = 0L
    @Volatile private var acceptedBytes = 0L
    private var reservedBytes = 1024L // header + footer conservative reservation
    private var config = false
    private var lastFrame = 0L
    private var lastPts = 0L
    private var lastNs = 0L
    @Volatile private var failed = false
    @Volatile private var writerClosed = false
    private val deadline = Math.addExact(startNs, limits.windowNs)
    private val writer: Thread

    init {
        require(request > 0 && startNs > 0 && Regex("run-[a-f0-9-]{36}").matches(captureName))
        require(SourceFrameGate(request).bind(request, this.boundary))
        require(startNs >= this.boundary[5] && deadline <= this.boundary[4])
        writer = Thread({ write() }, "tvlink-source-encoded").apply { isDaemon = true; start() }
    }

    fun csd(first: ByteArray, second: ByteArray) = offer(Record(0, 0, 0, 0, startNs, first, second))
    fun frame(frame: Long, ptsUs: Long, flags: Int, kind: Int, arrivalNs: Long, bytes: ByteArray) =
        offer(Record(frame, ptsUs, flags, kind, arrivalNs, bytes))

    private fun offer(record: Record): Boolean {
        // Atomic entry precedes all mutable state. Closing sets a permanent admission bit;
        // later calls are uncovered and never alter footer counters or producer ownership.
        val ticket = admission.getAndIncrement()
        try {
            if (ticket and ADMISSION_CLOSED != 0L || record.ns >= deadline || end.get() != 0L) return false
            val current = Thread.currentThread()
            if (producer.get() == null) producer.compareAndSet(null, current)
            if (producer.get() !== current) {
                producerViolation = true
                loss.incrementAndGet()
                return false
            }
            return enqueue(record)
        } finally {
            admission.decrementAndGet()
            LockSupport.unpark(writer)
        }
    }

    private fun enqueue(record: Record): Boolean {
        // Outside the declared window is uncovered, not evidence loss or a source drop.
        if (record.ns >= deadline || end.get() != 0L) return false
        if (failed || producerViolation) { loss.incrementAndGet(); return false }
        val retainedEntries = publishedEntries - releasedEntries.get()
        val retainedBytes = publishedBytes - releasedBytes.get()
        val isConfig = record.second != null
        if (record.ns < startNs || record.bytes.isEmpty() ||
            record.bytes.size > limits.queueBytes - (if (isConfig) 12 else 40) ||
            (isConfig && (config || record.bytes.size > 4096 || record.second!!.size !in 1..4096)) ||
            (!isConfig && (!config || record.frame <= 0 || record.pts <= 0 || record.flags and 2 != 0 || record.kind !in 1..2 ||
                record.frame <= lastFrame || record.pts <= lastPts || record.ns < lastNs ||
                record.pts > Long.MAX_VALUE / 1000 || record.pts * 1000 < boundary[3] ||
                record.pts * 1000 >= boundary[4] || record.pts * 1000 > record.ns)) ||
            (!isConfig && acceptedCount >= limits.accessUnits) ||
            record.size > limits.queueBytes - retainedBytes || retainedEntries >= limits.entries ||
            record.size > limits.fileBytes - reservedBytes) {
            loss.incrementAndGet(); return false
        }
        publishedBytes += record.size
        peakBytes = maxOf(peakBytes, (retainedBytes + record.size).toInt())
        peakEntries = maxOf(peakEntries, (retainedEntries + 1).toInt())
        reservedBytes += record.size
        if (isConfig) config = true else { acceptedCount++; acceptedBytes += record.bytes.size
            lastFrame = record.frame; lastPts = record.pts; lastNs = record.ns }
        // Publish last: the writer sees fully initialized metadata/counters via the slot.
        queue.set((publishedEntries % limits.entries).toInt(), record)
        publishedEntries++
        return true
    }

    /** Signal only; neither control nor codec waits for the diagnostic writer. */
    override fun close() {
        end.compareAndSet(0, minOf(clock(), deadline))
        admission.getAndUpdate { it or ADMISSION_CLOSED }
        LockSupport.unpark(writer)
    }

    internal fun awaitClosed(timeoutMs: Long): Boolean { writer.join(timeoutMs); return writerClosed && !writer.isAlive }

    private fun write() {
        var count = 0L; var bytes = 0L
        var fileClosed = false
        var directoryOwned = false
        var admissionDeadline = 0L
        var consumed = 0L
        try {
            val parent = checkNotNull(directory.parentFile)
            ensureParentDirectory(parent)
            check(directory.mkdir()) { "Evidence directory collision" }
            directoryOwned = true
            val stream = openForTest?.invoke() ?: Files.newOutputStream(File(directory, "encoded.v1.bin").toPath(), CREATE_NEW, WRITE)
            DataOutputStream(BufferedOutputStream(stream, 8192)).use { out ->
                out.writeBytes("TVLSE001"); out.writeInt(1); out.writeLong(request)
                out.writeLong(startNs); out.writeLong(deadline); out.writeInt(1920); out.writeInt(1080)
                boundary.forEach(out::writeLong)
                out.writeUTF(captureName); out.writeUTF(uuid)
                out.writeUTF("phone_System.nanoTime_ns_PTS_us")
                out.writeUTF("dev.tvlink.testsource/dev.tvlink.testsource.SourceActivity")
                while (true) {
                    if (clock() >= deadline) close()
                    val slot = (consumed % limits.entries).toInt()
                    val record = queue.get(slot)
                    if (record == null) {
                        if (admission.get() and ADMISSION_CLOSED != 0L) {
                            if (admissionDeadline == 0L) admissionDeadline = System.nanoTime() + OFFER_DRAIN_NS
                            // Acquire the final offer exit, then re-read its publication. Reading
                            // the empty slot before checking admission alone can lose the last AU.
                            if (admission.get() == ADMISSION_CLOSED) {
                                if (queue.get(slot) == null) break
                                continue
                            }
                            check(System.nanoTime() < admissionDeadline) { "Evidence offer drain timeout" }
                        }
                        LockSupport.parkNanos(if (admissionDeadline != 0L) 100_000L else
                            minOf(20_000_000L, (deadline - clock()).coerceAtLeast(1)))
                        continue
                    }
                    try {
                        if (record.second != null) {
                            out.writeInt(1); out.writeInt(record.bytes.size); out.write(record.bytes)
                            out.writeInt(record.second.size); out.write(record.second)
                        } else {
                            out.writeInt(2); out.writeLong(record.frame); out.writeLong(record.pts)
                            out.writeInt(record.flags); out.writeInt(record.kind); out.writeLong(record.ns)
                            out.writeInt(record.bytes.size); out.write(record.bytes)
                            count++; bytes += record.bytes.size
                        }
                    } finally {
                        queue.set(slot, null)
                        releasedBytes.addAndGet(record.size.toLong())
                        releasedEntries.incrementAndGet()
                        consumed++
                    }
                }
                out.writeInt(-1); out.writeLong(end.get()); out.writeLong(count); out.writeLong(bytes)
                out.writeLong(acceptedCount); out.writeLong(acceptedBytes); out.writeLong(loss.get())
                out.writeBoolean(false); out.writeBoolean(true); out.writeInt(peakBytes); out.writeInt(peakEntries)
            }
            fileClosed = true
        } catch (_: Exception) {
            failed = true
            end.compareAndSet(0, minOf(clock(), deadline))
            admission.getAndUpdate { it or ADMISSION_CLOSED }
        } finally {
            // Writer alone waits for already-entered offers before taking final loss counters.
            if (admissionDeadline == 0L) admissionDeadline = System.nanoTime() + OFFER_DRAIN_NS
            while (admission.get() != ADMISSION_CLOSED && System.nanoTime() < admissionDeadline) {
                LockSupport.parkNanos(100_000L)
            }
            if (admission.get() != ADMISSION_CLOSED) { failed = true; fileClosed = false }
            for (slot in 0 until limits.entries) queue.set(slot, null)
            // Sidecar confirms actual stream close; binary footer alone cannot prove close succeeded.
            val footer = "{\"schema\":1,\"request\":$request,\"end_ns\":${end.get()},\"count\":$count,\"bytes\":$bytes," +
                "\"accepted_count\":$acceptedCount,\"accepted_bytes\":$acceptedBytes,\"loss\":${loss.get()}," +
                "\"write_failure\":$failed,\"closed\":$fileClosed,\"peak_queue_bytes\":$peakBytes,\"peak_queue_entries\":$peakEntries}\n"
            if (directoryOwned) runCatching { Files.write(File(directory, "footer.json").toPath(), footer.toByteArray(Charsets.UTF_8), CREATE_NEW, WRITE) }
                .onFailure { failed = true }
            writerClosed = true
        }
    }

    companion object {
        internal fun ensureParentDirectory(parent: File) {
            // Another writer may create the shared parent after the first check.
            // A failed mkdirs is usable only if the parent is now a directory.
            check(parent.isDirectory || parent.mkdirs() || parent.isDirectory)
        }

        private const val ADMISSION_CLOSED = 1L shl 60
        private const val OFFER_DRAIN_NS = 1_000_000_000L
        fun qualified(native: Boolean, debug: Boolean, component: String, bound: Boolean, current: Boolean) =
            native && debug && component == DebugSourcePolicy.COMPONENT && bound && current
    }
}
