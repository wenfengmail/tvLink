package dev.tvlink.diagnostics

import dev.tvlink.protocol.AacJournalSchema
import dev.tvlink.timing.NumericJournal
import java.io.Closeable
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

/** Independent 60s numeric AAC journal, stream 71. Footer records every lost/capped/contended row. */
internal class AacNumericJournal(private val directory: File, request: Long, generation: Long) : Closeable {
    private val start = System.nanoTime()
    private val ended = AtomicBoolean()
    private val serial = AtomicLong()
    private val metadata = Executors.newSingleThreadExecutor { Thread(it, "tvlink-aac-metadata").apply { isDaemon = true } }
    private val codecRecorded = AtomicBoolean()
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "tvlink-aac-journal-bound").apply { isDaemon = true } }
    private val journal = NumericJournal(71, 50000, 2048, aacPieces = true, onFailure = {
        runCatching { File(directory, "writer-error.txt").writeText(it.javaClass.simpleName) }
    }) { File(directory, "aac.v1.bin").outputStream() }
    init {
        journal.record(1, start, request, generation, 60_000_000_000L, 48000, 2, 192000)
        timer.schedule({ close() }, 60, TimeUnit.SECONDS)
    }
    fun event(name: String, values: LongArray) {
        val now = System.nanoTime()
        if (ended.get() || now - start >= 60_000_000_000L) return
        val event = requireNotNull(AacJournalSchema.events[name])
        require(values.size == event.words)
        journal.recordAac(event.code, now, serial.getAndIncrement(), values)
    }
    fun codec(name: String, softwareKind: Int) {
        if (ended.get() || !codecRecorded.compareAndSet(false, true)) return
        runCatching { metadata.execute {
            File(directory, "codec.json").writeText(JSONObject().put("schema", "aac-runtime-v1")
                .put("name", name).put("software_kind", softwareKind)
                .put("software_codebook", "0=API28_unknown,1=software,2=hardware,3=other")
                .put("clock", "local_monotonic").put("timestamp_basis", "pipe_receipt_not_capture_PTS").toString())
        } }
    }
    override fun close() {
        if (ended.compareAndSet(false, true)) { journal.finish(System.nanoTime()); timer.shutdown(); metadata.shutdown() }
    }
    fun closeAndAwait(budgetMs: Long): Boolean {
        if (budgetMs <= 0) { close(); return false }
        close(); val deadline = System.nanoTime() + budgetMs.coerceIn(0, 2000) * 1_000_000
        val left = (deadline - System.nanoTime()) / 1_000_000
        if (left <= 0) return false
        val writer = journal.awaitWriter(left)
        return writer && metadata.awaitTermination((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
    }
}
