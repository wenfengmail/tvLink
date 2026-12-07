package dev.tvlink.phone

import android.os.IBinder
import android.os.ParcelFileDescriptor
import dev.tvlink.diagnostics.AacCodecOwner
import dev.tvlink.protocol.*
import java.io.Closeable
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Explicit Debug candidate. Uses only the original strict UID pipe. */
internal class PhoneAacAudio(private val shell: IShellDiagnostics, private val owner: IBinder,
    private val offer: AudioOffer, private val address: InetAddress, private val optIn: AacOptIn,
    private val current: () -> Boolean, private val state: (String) -> Unit,
    private val numericCaller: (String, LongArray) -> Unit = { _, _ -> },
    private val evidence: dev.tvlink.diagnostics.AacNumericJournal? = null) : PhoneAudioWorker {
    private data class Chunk(val seq: Long, val receipt: Long, val bytes: ByteArray)
    private val activeWorkers = java.util.concurrent.atomic.AtomicInteger(1)
    private fun workerExited() { if(activeWorkers.decrementAndGet()==0) evidence?.close() }
    private val ended = AtomicBoolean()
    private val cleanup = AtomicBoolean()
    private val socket = Socket()
    private val incarnation = android.os.Binder()
    private val pipe = AtomicReference<ParcelFileDescriptor?>()
    private val child = AtomicReference<AacAudioChild?>()
    private val chunks = ArrayBlockingQueue<Chunk>(3)
    private val aus = AacTimedQueue()
    private val configured = CountDownLatch(1)
    private var reader: Thread? = null
    private var encoder: Thread? = null
    private var sender: Thread? = null
    private fun numeric(name: String, values: LongArray) { evidence?.event(name, values); numericCaller(name, values) }
    private fun valid() = !ended.get() && current()
    override fun start() {
        check(encoder == null && optIn.allowed && offer.generation == 1L && valid())
        encoder = Thread({
            val source = AacSourceFrames()
            val pending = PtsAssociation()
            var rawOutputs = 0L
            var codec: AacCodecOwner? = null
            var outputs = 0L
            var stage = AacJournalSchema.Stage.H1CHILD
            fun enter(next: AacJournalSchema.Stage) { if (stage != next) { stage = next; numeric("stage", longArrayOf(1, next.code)) } }
            numeric("stage", longArrayOf(1, stage.code))
            try {
                val peer = AacAudioChild.connect(offer, address, optIn, ::valid, socket = socket)
                child.set(peer)
                if (!valid()) { child.compareAndSet(peer, null); peer.close(); error("AAC_CANCELLED") }
                numeric("authenticated_route", peer.routeNumbers())
                enter(AacJournalSchema.Stage.H2CODEC_CREATE)
                val activeCodec = AacCodecOwner.encoder(); codec = activeCodec
                activeCodec.observeOutput(1, ::numeric)
                evidence?.codec(activeCodec.name, activeCodec.softwareKind)
                numeric("encoder_codec_name_hash", longArrayOf(activeCodec.name.hashCode().toLong(), AacFormat.RATE.toLong(), AacFormat.BITRATE.toLong()))
                check(valid())
                enter(AacJournalSchema.Stage.H3SHELL_PIPE)
                val fd = shell.openTargetAudioIncarnation(owner, incarnation); pipe.set(fd)
                if (!valid()) { pipe.compareAndSet(fd, null); fd.close(); error("AAC_CANCELLED") }
                activeWorkers.incrementAndGet()
                reader = Thread({
                    try {
                        numeric("stage", longArrayOf(2, AacJournalSchema.Stage.H4READ.code))
                        ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
                            var seq = 0L
                            while (valid()) {
                                val bytes = ByteArray(AudioPcm.FRAME_BYTES)
                                try {
                                    var offset = 0
                                    while (offset < bytes.size) { val n = input.read(bytes, offset, bytes.size - offset); if (n < 0) throw java.io.EOFException(); check(n > 0); offset += n }
                                    val chunk = Chunk(seq++, System.nanoTime(), bytes)
                                    synchronized(chunks) {
                                        if (!valid()) bytes.fill(0)
                                        else if (!chunks.offer(chunk)) { chunks.poll()?.bytes?.fill(0); check(chunks.offer(chunk)) }
                                    }
                                } catch (e: Exception) { bytes.fill(0); throw e }
                            }
                        }
                    } catch (e: Exception) { numeric("stage_failure", AacJournalSchema.failure(2, AacJournalSchema.Stage.H4READ, e)); if (valid()) state("FAILED_AAC_CAPTURE") }
                    finally { close(); workerExited() }
                }, "tvlink-aac-source").apply { start() }
                activeWorkers.incrementAndGet()
                sender = Thread({
                    try {
                        numeric("stage", longArrayOf(3, AacJournalSchema.Stage.H8SEND.code))
                        check(configured.await(5, TimeUnit.SECONDS) && valid())
                        while (valid()) {
                            val claim = aus.claim()
                            if (claim == null) { Thread.sleep(2); continue }
                            try { if (valid() && aus.fresh(claim)) { val begin = System.nanoTime(); peer.send(claim.au); numeric("send", longArrayOf(claim.au.sequence, begin, System.nanoTime(), claim.au.payload.size.toLong())) } }
                            finally { aus.release(claim) }
                        }
                    } catch (e: Exception) { numeric("stage_failure", AacJournalSchema.failure(3, AacJournalSchema.Stage.H8SEND, e)); if (valid()) state("FAILED_AAC_SEND") }
                    finally { close(); workerExited() }
                }, "tvlink-aac-send").apply { start() }
                var lastSource = System.nanoTime()
                var sentConfig = false
                fun submit(bytes: ByteArray, pts: Long): Boolean {
                    enter(AacJournalSchema.Stage.H6INPUT)
                    return activeCodec.input(bytes, pts)
                }
                fun drain(): Boolean {
                    enter(AacJournalSchema.Stage.H7OUTPUT)
                    return activeCodec.drain({ format ->
                    enter(AacJournalSchema.Stage.H5FORMAT_VERIFY)
                    AacCodecOwner.observeFormat(format, 2, ::numeric)
                    check(!sentConfig)
                    val csd = AacCodecOwner.verifyEncoded(format)
                    numeric("encoded_format", longArrayOf(format.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE).toLong(),
                        format.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT).toLong(),
                        (if (format.containsKey(android.media.MediaFormat.KEY_AAC_PROFILE)) format.getInteger(android.media.MediaFormat.KEY_AAC_PROFILE).toLong() else -1L), format.getInteger(android.media.MediaFormat.KEY_BIT_RATE).toLong()))
                    numeric("format_delay_padding", longArrayOf(
                        if (format.containsKey(android.media.MediaFormat.KEY_ENCODER_DELAY)) format.getInteger(android.media.MediaFormat.KEY_ENCODER_DELAY).toLong() else -1,
                        if (format.containsKey(android.media.MediaFormat.KEY_ENCODER_PADDING)) format.getInteger(android.media.MediaFormat.KEY_ENCODER_PADDING).toLong() else -1))
                    enter(AacJournalSchema.Stage.H8SEND)
                    try { peer.sendActualConfig(csd); numeric("actual_csd", longArrayOf(csd[0].toLong() and 255, csd[1].toLong() and 255)) }
                    finally { csd.fill(0) }
                    sentConfig = true; configured.countDown()
                    state("DEBUG_AAC_LOSSY_192K_AUDIBLE_UNVERIFIED")
                }, { pts, flags, bytes ->
                    enter(AacJournalSchema.Stage.H7OUTPUT)
                    if (flags and android.media.MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && bytes.isNotEmpty()) {
                        if (pts < 0) numeric("unsupported_negative_priming_pts", longArrayOf(pts))
                        check(sentConfig) { "UNSUPPORTED_AAC_CONFIG_NOT_READY" }
                        check(pts >= 0) { "UNSUPPORTED_AAC_PRIMING_PTS" }
                        val frame = checkNotNull(pending.take(pts)) { "UNSUPPORTED_AAC_OUTPUT_PTS" }
                        numeric("encoded", longArrayOf(outputs, frame.sourceSample, frame.receiptNs, System.nanoTime(), bytes.size.toLong()))
                        val au = AacFormat.Au(outputs++, frame.ordinal * 1024, frame.receiptNs, bytes)
                        if (System.nanoTime() - frame.receiptNs < AudioPcm.MAX_AGE_NS) aus.offer(au, frame.receiptNs)
                        else numeric("encoder_stale", longArrayOf(au.sequence))
                    }
                }, { pts, flags, bytes ->
                    val keys = pending.keys
                    numeric("raw_codec_output", longArrayOf(1, rawOutputs++, pts, flags.toLong(), bytes.toLong(), pending.size.toLong(),
                        keys.getOrElse(0) { -1 }, keys.getOrElse(1) { -1 }, keys.getOrElse(2) { -1 }, pending.nearest(pts)))
                })
                }
                while (valid()) {
                    check(pending.frames.none { System.nanoTime() - it.receiptNs >= AudioPcm.MAX_AGE_NS }) { "UNSUPPORTED_AAC_ENCODER_AGE" }
                    enter(AacJournalSchema.Stage.H7OUTPUT)
                    while (valid() && drain()) { }
                    enter(AacJournalSchema.Stage.H4READ)
                    val chunk = chunks.poll(2, TimeUnit.MILLISECONDS)
                    if (chunk == null) { check(System.nanoTime() - lastSource < 2_000_000_000L); continue }
                    lastSource = System.nanoTime()
                    try {
                        if (lastSource - chunk.receipt >= AudioPcm.MAX_AGE_NS) continue
                        val frame = source.append(chunk.seq, chunk.receipt, chunk.bytes)
                        numeric("source_gap_tail", longArrayOf(chunk.seq, source.missingSourceSamples, source.discardedTailSamples, source.tailSamples.toLong()))
                        if (frame == null) continue
                        try {
                            val pts = PtsAssociation.floorPts(frame.ordinal)
                            check(pending.size < 3) { "UNSUPPORTED_AAC_ENCODER_DELAY" }
                            enter(AacJournalSchema.Stage.H6INPUT)
                            while (valid()) {
                                if (submit(frame.pcm, pts)) {
                                    val submitNs = System.nanoTime()
                                    pending.add(pts, frame)
                                    numeric("codec_input", longArrayOf(1, frame.ordinal, pts, frame.sourceSample, frame.receiptNs, submitNs, pending.size.toLong(), frame.ordinal * 1024))
                                    break
                                }
                                drain(); check(System.nanoTime() - frame.receiptNs < AudioPcm.MAX_AGE_NS) { "UNSUPPORTED_AAC_ENCODER_AGE" }; Thread.sleep(1)
                            }
                        } finally { frame.pcm.fill(0) }
                    } finally { chunk.bytes.fill(0) }
                }
            } catch (e: Exception) {
                numeric("stage_failure", AacJournalSchema.failure(1, stage, e))
                if (valid()) state(if(e.message?.contains("UNSUPPORTED")==true) "UNSUPPORTED_AAC_ENCODER" else "FAILED_AAC_ENCODER")
            }
            finally {
                enter(AacJournalSchema.Stage.CLEANUP)
                close(); Thread.interrupted()
                val released = runCatching { codec?.close(); true }.getOrDefault(false)
                source.close()
                numeric("encoder_queue_cleanup", longArrayOf(aus.drops, aus.stale, aus.discardedOnClose, pending.size.toLong()))
                pending.clear()
                numeric("tail_not_drained", longArrayOf(source.discardedTailSamples, source.missingSourceSamples, outputs))
                val captureReleased = runCatching { shell.closeTargetAudioIncarnation(owner, incarnation) }.getOrDefault(false)
                cleanup.set(released && captureReleased)
                offer.erase(); workerExited()
            }
        }, "tvlink-aac-encoder").apply { start() }
    }
    override fun discardUnstarted() { close(); offer.erase(); evidence?.close() }
    override fun close() {
        if (!ended.compareAndSet(false, true)) return
        runCatching { socket.close() }; child.getAndSet(null)?.close(); runCatching { pipe.getAndSet(null)?.close() }
        configured.countDown(); aus.close()
        synchronized(chunks) { chunks.forEach { it.bytes.fill(0) }; chunks.clear() }
        reader?.interrupt(); sender?.interrupt(); encoder?.interrupt()
    }
    override fun closeAndAwait(): Boolean {
        close(); val deadline = System.nanoTime() + 2_000_000_000L
        for (thread in listOf(reader, encoder, sender)) {
            val left = (deadline - System.nanoTime()) / 1_000_000
            if (left <= 0 || !MediaThreadHandoff.stopped(thread, left.coerceAtMost(2000), 2000)) return false
        }
        val stopped = cleanup.get() && activeWorkers.get()==0 && reader?.isAlive != true && encoder?.isAlive != true && sender?.isAlive != true
        return stopped && (evidence?.closeAndAwait(((deadline - System.nanoTime()) / 1_000_000).coerceAtLeast(0)) ?: true)
    }
}
