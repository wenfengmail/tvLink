package dev.tvlink.receiver

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import dev.tvlink.diagnostics.AacCodecOwner
import dev.tvlink.protocol.*
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Receives only a factory-authenticated AAC child. Decoder and AudioTrack share one owner thread. */
internal class TvAacAudio(private val child: AacAudioChild, private val current: () -> Boolean,
    private val state: (String) -> Unit, private val numericCaller: (String, LongArray) -> Unit = { _, _ -> },
    private val evidence: dev.tvlink.diagnostics.AacNumericJournal? = null) : TvAudioWorker {
    private val activeWorkers = java.util.concurrent.atomic.AtomicInteger(2)
    private val eofIntent = AudioEofIntent()
    private fun workerExited() { if(activeWorkers.decrementAndGet()==0) evidence?.close() }
    private val ended = AtomicBoolean()
    private val cleanup = AtomicBoolean()
    private val aus = AacTimedQueue()
    private val config = CountDownLatch(1)
    private var receiver: Thread? = null
    private var player: Thread? = null
    private fun numeric(name: String, values: LongArray) { evidence?.event(name, values); numericCaller(name, values) }
    private fun valid() = !ended.get() && current()
    override fun start() {
        check(player == null && valid())
        receiver = Thread({
            try {
                numeric("stage", longArrayOf(4, AacJournalSchema.Stage.H1CHILD.code))
                numeric("authenticated_route", child.routeNumbers())
                check(child.receive() == null) { "AAC_CONFIG_FIRST" }; config.countDown()
                while (valid()) {
                    val au = checkNotNull(child.receive())
                    try { numeric("receive", longArrayOf(au.sequence, au.sampleIndex, System.nanoTime(), au.payload.size.toLong())); if (valid()) aus.offer(au) }
                    finally { au.payload.fill(0) }
                }
            } catch (e: Exception) {
                numeric("stage_failure", AacJournalSchema.failure(4, AacJournalSchema.Stage.H1CHILD, e))
                val normal = e is java.io.EOFException && eofIntent.awaitNormal()
                if (valid() && !normal) state("FAILED_AAC_RECEIVE")
            }
            finally { close(); workerExited() }
        }, "tvlink-aac-receive").apply { start() }
        player = Thread({
            var codec: AacCodecOwner? = null
            var track: AudioTrack? = null
            val pending = LinkedHashMap<Long, Long>()
            var rawOutputs = 0L
            var inputOrdinal = 0L
            var decoded = 0L
            var stale = 0L
            var stage = AacJournalSchema.Stage.H1CHILD
            fun enter(next: AacJournalSchema.Stage) { if(stage != next) { stage = next; numeric("stage", longArrayOf(5, next.code)) } }
            numeric("stage", longArrayOf(5, stage.code))
            try {
                check(config.await(5, TimeUnit.SECONDS) && valid())
                enter(AacJournalSchema.Stage.H2CODEC_CREATE)
                val activeCodec = AacCodecOwner.decoder(); codec = activeCodec
                evidence?.codec(activeCodec.name, activeCodec.softwareKind)
                numeric("decoder_codec_name_hash", longArrayOf(activeCodec.name.hashCode().toLong()))
                val min = AudioTrack.getMinBufferSize(AacFormat.RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
                check(min > 0 && min <= AudioPcm.FRAME_BYTES * 8) { "UNSUPPORTED_AAC_TRACK_BUFFER" }
                val activeTrack = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(AacFormat.RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                    .setBufferSizeInBytes(maxOf(min, AudioPcm.FRAME_BYTES * 2)).setTransferMode(AudioTrack.MODE_STREAM).build()
                track = activeTrack; check(activeTrack.state == AudioTrack.STATE_INITIALIZED && valid()); activeTrack.play()
                numeric("track_format", longArrayOf(activeTrack.sampleRate.toLong(), 2, activeTrack.bufferSizeInFrames.toLong(), min.toLong()))
                var outputFormat = false
                fun submit(bytes: ByteArray, pts: Long): Boolean {
                    enter(AacJournalSchema.Stage.H6INPUT)
                    return activeCodec.input(bytes, pts)
                }
                fun drain(): Boolean {
                    enter(AacJournalSchema.Stage.H7OUTPUT)
                    return activeCodec.drain({ format ->
                    enter(AacJournalSchema.Stage.H5FORMAT_VERIFY)
                    AacCodecOwner.observeFormat(format, 3, ::numeric)
                    AacCodecOwner.verifyDecoded(format); outputFormat = true
                    numeric("decoded_format", longArrayOf(format.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE).toLong(),
                        format.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT).toLong(),
                        if(format.containsKey(android.media.MediaFormat.KEY_PCM_ENCODING)) format.getInteger(android.media.MediaFormat.KEY_PCM_ENCODING).toLong() else -1))
                }, { pts, _, pcm ->
                    enter(AacJournalSchema.Stage.H7OUTPUT)
                    check(outputFormat && pts >= 0 && pcm.size % 4 == 0 && pcm.size <= AacFormat.PCM_BYTES * 2) { "UNSUPPORTED_AAC_DECODED_PCM" }
                    val receipt = checkNotNull(pending.remove(pts)) { "UNSUPPORTED_AAC_DECODER_PTS" }
                    val deadline = receipt + AudioPcm.MAX_AGE_NS
                    var offset = 0
                    while (valid() && offset < pcm.size && System.nanoTime() < deadline) {
                        val begin = System.nanoTime()
                        val n = activeTrack.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                        numeric("track_write", longArrayOf(pts, begin, System.nanoTime(), n.toLong()))
                        check(n >= 0 && n % 4 == 0)
                        if (n == 0) Thread.sleep(2) else offset += n
                    }
                    if (offset < pcm.size) stale++
                    decoded += offset / 4
                    numeric("decoded_head", longArrayOf(pts, receipt, System.nanoTime(), decoded, activeTrack.playbackHeadPosition.toLong() and 0xffffffffL,
                        activeTrack.underrunCount.toLong(), (activeTrack.routedDevice?.type ?: -1).toLong(), stale))
                    if (activeTrack.playbackHeadPosition != 0) state("DEBUG_AAC_PLAYBACK_HEAD_ADVANCING_UNVERIFIED_AUDIBLE")
                }, { pts, flags, bytes ->
                    val keys = pending.keys.toList()
                    val nearest = keys.minByOrNull { if (pts < 0) it else kotlin.math.abs(it - pts) } ?: -1L
                    numeric("raw_codec_output", longArrayOf(5, rawOutputs++, pts, flags.toLong(), bytes.toLong(), pending.size.toLong(),
                        keys.getOrElse(0) { -1 }, keys.getOrElse(1) { -1 }, keys.getOrElse(2) { -1 }, nearest))
                })
                }
                var lastAu = System.nanoTime()
                while (valid()) {
                    check(AacInputAdmission.pendingFresh(pending.values, System.nanoTime())) { "UNSUPPORTED_AAC_DECODER_AGE" }
                    enter(AacJournalSchema.Stage.H7OUTPUT)
                    while (valid() && drain()) { }
                    when (AacInputAdmission.decide(pending.size, valid())) {
                        AacInputAdmission.Decision.CANCEL -> break
                        AacInputAdmission.Decision.WAIT -> { Thread.sleep(2); continue }
                        AacInputAdmission.Decision.CLAIM -> Unit
                    }
                    val claim = aus.claim()
                    if (claim == null) { check(System.nanoTime() - lastAu < 2_000_000_000L); Thread.sleep(2); continue }
                    lastAu = System.nanoTime()
                    try {
                        val pts = claim.au.sampleIndex * 1_000_000 / AacFormat.RATE
                        var submitted = false
                        enter(AacJournalSchema.Stage.H6INPUT)
                        while (valid() && aus.fresh(claim)) {
                            if (submit(claim.au.payload, pts)) {
                                val submitNs = System.nanoTime()
                                submitted = true; pending[pts] = claim.enqueuedNs
                                numeric("codec_input", longArrayOf(5, inputOrdinal++, pts, -1, claim.enqueuedNs, submitNs, pending.size.toLong(), claim.au.sampleIndex))
                                break
                            }
                            drain(); Thread.sleep(1)
                        }
                        // queueInputBuffer copies the AU; keep only its local age origin until actual output.
                        if (!submitted) stale++
                    } finally { aus.release(claim) }
                }
            } catch (e: Exception) {
                numeric("stage_failure", AacJournalSchema.failure(5, stage, e))
                if (valid()) state(if(e.message?.contains("UNSUPPORTED")==true) "UNSUPPORTED_AAC_DECODER" else "FAILED_AAC_DECODER")
            }
            finally {
                enter(AacJournalSchema.Stage.CLEANUP)
                close(); Thread.interrupted()
                var ok = true
                if (!runCatching { track?.let { try { it.pause(); it.flush() } finally { it.release() } } }.isSuccess) ok = false
                if (!runCatching { codec?.close() }.isSuccess) ok = false
                numeric("cancel_tail_not_drained", longArrayOf(pending.size.toLong(), decoded, stale, aus.drops, aus.stale))
                numeric("receiver_queue_cleanup", longArrayOf(aus.discardedOnClose))
                pending.clear(); cleanup.set(ok); workerExited()
            }
        }, "tvlink-aac-decode-track").apply { start() }
    }
    override fun discardUnstarted() { close(); evidence?.close() }
    override fun normalIntent() { eofIntent.normal() }
    override fun owns(channel: SecureLink) = false
    override fun close() {
        if (!ended.compareAndSet(false, true)) return
        child.close(); aus.close(); config.countDown(); receiver?.interrupt(); player?.interrupt()
    }
    override fun closeAndAwait(): Boolean {
        return closeAndAwait(2000)
    }
    fun closeAndAwait(budgetMs: Long): Boolean {
        close()
        if (budgetMs <= 0) return false
        val deadline = System.nanoTime() + budgetMs.coerceAtMost(2000) * 1_000_000L
        for (thread in listOf(receiver, player)) {
            val left = (deadline - System.nanoTime()) / 1_000_000
            if (left <= 0 || !MediaThreadHandoff.stopped(thread, left.coerceAtMost(2000), 2000)) return false
        }
        val stopped = cleanup.get() && activeWorkers.get()==0 && receiver?.isAlive != true && player?.isAlive != true
        return stopped && (evidence?.closeAndAwait(((deadline - System.nanoTime()) / 1_000_000).coerceAtLeast(0)) ?: true)
    }
}
