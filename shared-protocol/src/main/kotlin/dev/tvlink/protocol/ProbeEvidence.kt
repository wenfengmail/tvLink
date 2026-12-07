package dev.tvlink.protocol

import java.io.BufferedOutputStream
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** Fixed schema: no text, addresses, identities, or payload accepted from callers. */
class ProbeEvidence private constructor(
    private val directory: File,
    private val chunkBytes: Int,
    queueSize: Int,
    private val preserveFirstChunks: Boolean = false,
) {
    enum class Lane(val limit: Int) { LAN(2), BENCH(2), MEDIA(8) }
    enum class WiredCapture(val directory: String, val seconds: Long, val rounds: Int) {
        COMPARISON("probe007/comparison", 45, 1), SUSTAINED("probe007/sustained", 88, 2);
        val spanNs get() = TimeUnit.SECONDS.toNanos(seconds)
    }
    enum class HeadlessCapture(val directory: String, val timingSlot: Int) {
        INITIAL("probe009/headless-1", 1), POSTFIX("probe009/headless-postfix-1", 2);
        val spanNs get() = TcpSampleWindow.SPAN_NS
    }
    data class HeadlessSelection(val capture: HeadlessCapture?)

    enum class Phase {
        TX, RX, TX_SUMMARY, RX_SUMMARY, MICRO, MICRO_SUMMARY, ENCODER, DECODER, RESOURCE,
        WALL_BUTTON, WALL_EXITING, WALL_QUIESCE, WALL_CODEC_RELEASE, WALL_TARGET_STOP,
        WALL_RETURN_TX, WALL_RETURN_RX, WALL_RELEASE, WALL_CALLBACK, WALL_SURFACE, WALL_ENABLED,
        BEGIN, STOP, ACK, FIRST_FRAME, READ_TERMINAL, TCP_LIMIT, VIDEO_RECOVERY,
    }
    enum class Outcome { OK, DEADLINE, CLOSED, FAILED, INCOMPLETE, REJECTED }
    data class Metric(
        val phase: Phase, val frame: Long = 0, val bytes: Long = 0, val ptsUs: Long = -1,
        val durationNs: Long = -1, val queue: Int = -1, val outcome: Outcome = Outcome.OK,
        val waitNs: Long = -1, val packNs: Long = -1, val cryptoNs: Long = -1,
        val ioNs: Long = -1, val flushNs: Long = -1, val copyNs: Long = -1,
        val checkNs: Long = -1, val recordNs: Long = -1, val gcCount: Long = -1,
        val heap: Long = -1, val thermal: Int = -1, val codec: Int = -1,
    ) {
        internal fun json(seq: Long, clockNs: Long) = "{\"seq\":$seq,\"clock_ns\":$clockNs," +
            "\"phase\":\"${phase.name}\",\"frame\":$frame,\"bytes\":$bytes,\"pts_us\":$ptsUs," +
            "\"duration_ns\":$durationNs,\"queue\":$queue,\"outcome\":\"${outcome.name}\"," +
            "\"wait_ns\":$waitNs,\"pack_ns\":$packNs,\"crypto_ns\":$cryptoNs,\"io_ns\":$ioNs," +
            "\"flush_ns\":$flushNs,\"copy_ns\":$copyNs,\"check_ns\":$checkNs,\"record_ns\":$recordNs," +
            "\"gc_count\":$gcCount,\"heap\":$heap,\"thermal\":$thermal,\"codec\":$codec}\n"
    }

    private class Row(val sequence: Long, val clockNs: Long, val metric: Metric?, val tcp: TcpSample?) {
        fun json() = if (metric != null) metric.json(sequence, clockNs) else checkNotNull(tcp).json(sequence, false)
    }
    private val queue = ArrayBlockingQueue<Row>(queueSize)
    private var offered = 0L
    private var dropped = 0L
    @Volatile private var closing = false
    private val worker = Thread(::persist, "tvlink-evidence").apply { isDaemon = true; start() }

    fun record(metric: Metric) = enqueue(metric, null)

    fun recordTcp(sample: TcpSample) = enqueue(null, sample)

    @Synchronized private fun enqueue(metric: Metric?, tcp: TcpSample?): Boolean {
        if (closing) return false
        return queue.offer(Row(++offered, tcp?.startNs ?: System.nanoTime(), metric, tcp)).also { if (!it) dropped++ }
    }

    @Synchronized fun finish() { closing = true }

    /** A failed window must seal the already reserved evidence without releasing the one-shot marker. */
    fun visibleTcpWindow(startNs: Long, spanNs: Long): TcpSampleWindow = try {
        TcpSampleWindow.forVisible(startNs, spanNs)
    } catch (invalid: IllegalArgumentException) {
        finish()
        throw invalid
    }

    internal fun await(timeoutMs: Long): Boolean {
        worker.join(timeoutMs)
        return !worker.isAlive
    }

    private fun persist() {
        var chunk = -1
        var used = 0
        var written = 0L
        var evicted = 0L
        var capped = 0L
        val rows = LongArray(2)
        var file: BufferedOutputStream? = null
        var error = false
        try {
            while (!closing || queue.isNotEmpty()) {
                val row = queue.poll(50, TimeUnit.MILLISECONDS)
                if (row == null) { file?.flush(); continue }
                val bytes = row.json().toByteArray(Charsets.US_ASCII)
                check(bytes.size <= chunkBytes)
                if (file == null || used + bytes.size > chunkBytes) {
                    if (preserveFirstChunks && chunk >= 1) {
                        capped++
                        continue
                    }
                    file?.close()
                    chunk++
                    val slot = chunk % 2
                    evicted += rows[slot]; rows[slot] = 0
                    val path = File(directory, "$slot.jsonl")
                    if (preserveFirstChunks) check(path.createNewFile())
                    file = path.outputStream().buffered(4096)
                    used = 0
                }
                file.write(bytes)
                used += bytes.size
                written++; rows[chunk % 2]++
            }
        } catch (_: Exception) { error = true }
        finally {
            if (runCatching { file?.close() }.isFailure) error = true
            val counters = synchronized(this) {
                closing = true
                val capCount = if (preserveFirstChunks) ",\"capped\":$capped" else ""
                "{\"offered\":$offered,\"queue_dropped\":$dropped,\"written\":$written," +
                    "\"evicted\":$evicted,\"last_chunk\":$chunk,\"io_error\":$error$capCount}\n"
            }
            runCatching { File(directory, "counts.json").writeText(counters, Charsets.US_ASCII) }
        }
    }

    companion object {
        /** mkdir is the durable reservation: a restart cannot replenish a diagnostic budget. */
        @Synchronized fun reserve(root: File, lane: Lane): ProbeEvidence? {
            val base = File(root, "probe005")
            if (!base.isDirectory && !base.mkdirs()) return null
            for (slot in 1..lane.limit) {
                val directory = File(base, "${lane.name.lowercase()}-$slot")
                if (directory.mkdir()) return ProbeEvidence(directory, 2 * 1024 * 1024, 512)
            }
            return null
        }

        @Synchronized fun reserveTcpMedia(root: File): ProbeEvidence? {
            val base = File(root, "probe006")
            if (!File(base, "armed").isDirectory) return null
            val directory = File(base, "media-1")
            return if (directory.mkdir()) ProbeEvidence(directory, 2 * 1024 * 1024, 512) else null
        }

        @Synchronized fun claimWiredCapture(root: File): WiredCapture? {
            val pending = WiredCapture.entries.singleOrNull {
                val dir = File(root, it.directory)
                File(dir, "selected").isDirectory && !File(dir, "claimed").exists()
            } ?: return null
            return pending.takeIf { File(root, "${it.directory}/claimed").mkdir() }
        }

        @Synchronized fun reserveWiredMedia(root: File, capture: WiredCapture): ProbeEvidence? {
            val base = File(root, capture.directory)
            if (!File(base, "claimed").isDirectory) return null
            for (slot in 1..capture.rounds) {
                val directory = File(base, "media-$slot")
                if (directory.isDirectory) continue
                if (!File(base, "armed-$slot").isDirectory) return null
                return if (directory.mkdir()) ProbeEvidence(directory, 2 * 1024 * 1024, 512) else null
            }
            return null
        }

        // Only a build with an evidence-backed fix may pin an approval ID here.
        private val postfixBuildId: String? = null

        @Synchronized fun selectHeadless(root: File): HeadlessSelection? = selectHeadless(root, postfixBuildId)

        @Synchronized internal fun selectHeadless(root: File, fixId: String?): HeadlessSelection? {
            val pending = HeadlessCapture.entries.filter {
                val base = File(root, it.directory)
                File(base, "selected").isDirectory && !File(base, "claimed").exists()
            }
            if (pending.isEmpty()) return null
            val profile = pending.singleOrNull() ?: return HeadlessSelection(null)
            val base = File(root, profile.directory)
            if (profile == HeadlessCapture.POSTFIX) {
                val initial = File(root, HeadlessCapture.INITIAL.directory)
                val approval = File(base, "fix-id")
                if (fixId.isNullOrBlank() || !File(initial, "media-1/counts.json").isFile ||
                    !runCatching { approval.length() == fixId.length.toLong() && approval.readText() == fixId }
                        .getOrDefault(false)) return HeadlessSelection(null)
            }
            return HeadlessSelection(profile.takeIf { File(base, "claimed").mkdir() })
        }

        @Synchronized fun reserveHeadlessMedia(root: File, capture: HeadlessCapture): ProbeEvidence? {
            val base = File(root, capture.directory)
            if (!File(base, "claimed").isDirectory || !File(base, "armed-1").isDirectory) return null
            val directory = File(base, "media-1")
            return if (directory.mkdir()) ProbeEvidence(directory, 2 * 1024 * 1024, 512) else null
        }

        fun openHdmiMedia(round: HdmiCapture.Round) = ProbeEvidence(round.directory, 4 * 1024 * 1024, 512)

        fun openVisibleMedia(directory: File) = ProbeEvidence(directory, 4 * 1024 * 1024, 512)

        fun openSessionMedia(directory: File) = ProbeEvidence(directory, 4 * 1024 * 1024, 512, preserveFirstChunks = true)

        internal fun forTest(directory: File, chunkBytes: Int, queueSize: Int, preserveFirstChunks: Boolean = false) =
            ProbeEvidence(directory, chunkBytes, queueSize, preserveFirstChunks)
    }
}
