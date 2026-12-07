package dev.tvlink.protocol

import java.nio.ByteBuffer

/** PCM candidate: 48 kHz stereo 16 bit, 1.536 Mbps before authenticated framing. */
object AudioPcm {
    const val RATE = 48000
    const val CHANNELS = 2
    const val FRAME_BYTES = 1920 // 10 ms; at most four queued chunks = 40 ms.
    const val MAX_AGE_NS = 80_000_000L
    // sourceNs is phone pipe receipt, not AudioRecord capture PTS. Absolute A/V sync is unverified.
    data class Chunk(val generation: Long, val sequence: Long, val sourceNs: Long, val pcm: ByteArray)
    fun encode(generation: Long, sequence: Long, sourceNs: Long, pcm: ByteArray): ByteArray {
        require(generation > 0 && sequence >= 0 && sourceNs >= 0 && pcm.size == FRAME_BYTES)
        return ByteBuffer.allocate(24 + pcm.size).putLong(generation).putLong(sequence).putLong(sourceNs).put(pcm).array()
    }
    fun parse(data: ByteArray, generation: Long): Chunk {
        require(data.size == 24 + FRAME_BYTES)
        val b = ByteBuffer.wrap(data); val g=b.long; val seq=b.long; val ns=b.long
        require(g == generation && g > 0 && seq >= 0 && ns >= 0)
        return Chunk(g,seq,ns,ByteArray(FRAME_BYTES).also { b.get(it) })
    }
    fun rms(pcm: ByteArray): Double {
        require(pcm.size == FRAME_BYTES)
        var energy=0.0
        for(i in pcm.indices step 2) {
            val sample=((pcm[i].toInt() and 255) or (pcm[i+1].toInt() shl 8)).toShort().toInt()
            energy += sample.toDouble()*sample
        }
        return kotlin.math.sqrt(energy/(pcm.size/2))
    }
    fun eligible(targetUid: Int, playbackUid: Int, usage: Int, captureAllowed: Boolean) =
        targetUid >= 10000 && playbackUid == targetUid && usage in setOf(0,1,14) && captureAllowed
    // Drift relative to a first-arrival anchor; source and receiver clocks are NEVER subtracted.
    fun relativeError(sourceNs: Long, sourceAnchorNs: Long, localNs: Long, localAnchorNs: Long): Long =
        (localNs-localAnchorNs) - (sourceNs-sourceAnchorNs)
}

/** Lifetime and replay guard belongs to one audio offer, independently of the video FIFO. */
class AudioLifetime(val request: Long, val generation: Long) {
    private var closed=false
    private var sequence=-1L
    @Synchronized fun accept(id: Long, gen: Long, seq: Long, ownerCurrent: Boolean): Boolean {
        if (closed || !ownerCurrent || id != request || gen != generation || seq <= sequence) return false
        sequence=seq; return true
    }
    @Synchronized fun close() { closed=true }
}
