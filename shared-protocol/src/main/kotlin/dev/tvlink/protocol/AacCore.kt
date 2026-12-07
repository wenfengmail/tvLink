package dev.tvlink.protocol

import java.io.Closeable
import java.nio.ByteBuffer
import java.util.ArrayDeque

/** Debug lossy candidate only. No codec, capture or default PCM routing is changed here. */
object AacFormat {
    const val RATE = 48000
    const val CHANNELS = 2
    const val BITRATE = 192000
    const val SAMPLES = 1024
    const val PCM_BYTES = SAMPLES * CHANNELS * 2
    const val MAX_AU_BYTES = 2048
    // Three frames including in-flight = 64 ms, below the existing 80 ms ceiling.
    const val QUEUE_SLOTS = 3
    private val asc = byteArrayOf(0x11, 0x90.toByte()) // AAC LC, 48 kHz, stereo, 1024 samples.
    fun verifiedConfig(binding: MediaBinding, actualCsd: ByteArray): ByteArray {
        require(actualCsd.contentEquals(asc)) { "aac_actual_csd" }
        return config(binding)
    }
    fun config(binding: MediaBinding): ByteArray = binding.withPayload(
        ByteBuffer.allocate(22).putInt(RATE).putInt(CHANNELS).putInt(BITRATE)
            .putInt(2).putInt(SAMPLES).put(asc).array())
    fun parseConfig(bytes: ByteArray, binding: MediaBinding) {
        require(bytes.size == MediaBinding.SIZE + 22 && bytes.contentEquals(config(binding))) { "aac_format" }
    }
    data class Au(val sequence: Long, val sampleIndex: Long, val sourceReceiptNs: Long, val payload: ByteArray)
    fun encode(binding: MediaBinding, au: Au): ByteArray {
        require(au.sequence >= 0 && au.sampleIndex >= 0 && au.sampleIndex % SAMPLES == 0L && au.sourceReceiptNs >= 0)
        require(au.payload.size in 1..MAX_AU_BYTES)
        return binding.withPayload(ByteBuffer.allocate(28 + au.payload.size).putLong(au.sequence)
            .putLong(au.sampleIndex).putLong(au.sourceReceiptNs).putInt(au.payload.size).put(au.payload).array())
    }
    fun parse(bytes: ByteArray, binding: MediaBinding): Au {
        require(bytes.size in (MediaBinding.SIZE + 29)..(MediaBinding.SIZE + 28 + MAX_AU_BYTES)) { "aac_length" }
        require(bytes.copyOfRange(0, MediaBinding.SIZE).contentEquals(binding.encode())) { "aac_binding" }
        val b = ByteBuffer.wrap(bytes, MediaBinding.SIZE, bytes.size - MediaBinding.SIZE)
        val seq = b.long; val sample = b.long; val ns = b.long; val size = b.int
        require(seq >= 0 && sample >= 0 && sample % SAMPLES == 0L && ns >= 0 && size == b.remaining())
        return Au(seq, sample, ns, ByteArray(size).also { b.get(it) })
    }
    fun sampleOffsetNs(frames: Long): Long {
        require(frames >= 0)
        return Math.addExact(Math.multiplyExact(frames / RATE, 1_000_000_000L), (frames % RATE) * 1_000_000_000L / RATE)
    }
}

/** Flags are exchanged only after original AudioOffer proof/binding on the child socket. */
data class AacOptIn(val debugBuild: Boolean, val mediaOn: Boolean, val explicitAac: Boolean, val udp: Boolean = false) {
    val allowed get() = debugBuild && mediaOn && explicitAac && !udp
    fun hello(binding: MediaBinding): ByteArray = binding.withPayload(byteArrayOf(
        if (debugBuild) 1 else 0, if (mediaOn) 1 else 0, if (explicitAac) 1 else 0, if (udp) 1 else 0))
    companion object {
        fun parse(bytes: ByteArray, binding: MediaBinding): AacOptIn {
            require(bytes.size == MediaBinding.SIZE + 4 && bytes.copyOfRange(0, MediaBinding.SIZE).contentEquals(binding.encode()))
            val flags = bytes.copyOfRange(MediaBinding.SIZE, bytes.size)
            require(flags.all { it == 0.toByte() || it == 1.toByte() })
            return AacOptIn(flags[0] == 1.toByte(), flags[1] == 1.toByte(), flags[2] == 1.toByte(), flags[3] == 1.toByte())
        }
        fun agreed(local: AacOptIn, remote: AacOptIn, current: Boolean) = current && local.allowed && remote.allowed
    }
}

/** Single owner gate: invalid input never advances sequence/config; close/revocation is terminal. */
class AacReceiveGate(private val binding: MediaBinding, private val current: () -> Boolean) : Closeable {
    private var configured = false
    private var closed = false
    private var sequence = -1L
    private var sample = -1L
    private var sourceReceipt = -1L
    fun accept(message: SecureLink.Message): AacFormat.Au? {
        if (!current()) close()
        check(!closed) { "aac_stale" }
        require(message.request == binding.request) { "aac_request" }
        when (message.type) {
            SecureLink.Type.AAC_CONFIG -> {
                check(!configured) { "aac_duplicate_config" }
                AacFormat.parseConfig(message.bytes, binding); configured = true; return null
            }
            SecureLink.Type.AAC_AU -> {
                check(configured) { "aac_before_config" }
                val au = AacFormat.parse(message.bytes, binding)
                require(au.sequence > sequence && au.sampleIndex > sample && au.sourceReceiptNs >= sourceReceipt) { "aac_replay" }
                sequence = au.sequence; sample = au.sampleIndex; sourceReceipt = au.sourceReceiptNs; return au
            }
            else -> error("aac_wrong_channel_type")
        }
    }
    override fun close() { closed = true }
}

/** Accumulates real 480-sample source blocks, retaining receipt-clock origin; never substitutes codec PTS. */
class AacPcmAccumulator : Closeable {
    data class Frame(val sampleIndex: Long, val sourceReceiptNs: Long, val pcm: ByteArray)
    private val pending = ByteArray(AacFormat.PCM_BYTES)
    private var count = 0
    private var sampleIndex = 0L
    private var firstReceipt = 0L
    private var previousReceipt = -1L
    private var closed = false
    val tailSamples get() = count / 4
    fun append(pcm: ByteArray, sourceReceiptNs: Long): Frame? {
        check(!closed)
        require(pcm.size == AudioPcm.FRAME_BYTES && sourceReceiptNs >= 0 && sourceReceiptNs >= previousReceipt)
        previousReceipt = sourceReceiptNs
        var offset = 0
        var frame: Frame? = null
        while (offset < pcm.size) {
            if (count == 0) firstReceipt = Math.addExact(sourceReceiptNs, AacFormat.sampleOffsetNs((offset / 4).toLong()))
            val take = minOf(pcm.size - offset, pending.size - count)
            pcm.copyInto(pending, count, offset, offset + take); count += take; offset += take
            if (count == pending.size) {
                frame = Frame(sampleIndex, firstReceipt, pending.copyOf())
                sampleIndex = Math.addExact(sampleIndex, AacFormat.SAMPLES.toLong())
                pending.fill(0); count = 0
            }
        }
        return frame
    }
    override fun close() { closed = true; pending.fill(0); count = 0 }
}

/** Small fixed queue including a claimed AU; release must acknowledge that exact claim. */
class AacAuQueue : Closeable {
    private val queued = ArrayDeque<AacFormat.Au>()
    private var claimed: AacFormat.Au? = null
    private var closed = false
    var drops = 0L; private set
    @Synchronized fun offer(au: AacFormat.Au): Boolean {
        check(!closed)
        require(au.payload.size in 1..AacFormat.MAX_AU_BYTES)
        if (queued.size + (if (claimed == null) 0 else 1) >= AacFormat.QUEUE_SLOTS) { drops++; return false }
        queued.addLast(au.copy(payload = au.payload.copyOf())); return true
    }
    @Synchronized fun claim(): AacFormat.Au? {
        check(!closed && claimed == null)
        return queued.pollFirst()?.also { claimed = it }
    }
    @Synchronized fun release(au: AacFormat.Au) { check(claimed === au); au.payload.fill(0); claimed = null }
    @Synchronized override fun close() {
        closed = true; queued.forEach { it.payload.fill(0) }; queued.clear()
        claimed?.payload?.fill(0); claimed = null
    }
}
