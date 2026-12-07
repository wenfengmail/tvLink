package dev.tvlink.phone

import dev.tvlink.protocol.AudioStatusGate

/** One run's presentation evidence. Authentication and binding parsing stay with the caller. */
internal class PhoneAudioStatusMerge(private val owner: Any, private val request: Long) {
    enum class Source { LOCAL, REMOTE }

    private var generation = 1L
    private var active = true
    private var gate = AudioStatusGate()
    private var remote: String? = null
    private var ended = false

    /** Explicit activation, never ordered by random request IDs. Older generations cannot reopen. */
    @Synchronized fun begin(nextGeneration: Long): Boolean {
        if (nextGeneration < generation || (nextGeneration == generation && !active)) return false
        if (nextGeneration > generation) {
            generation = nextGeneration
            active = true
            gate = AudioStatusGate()
            remote = null
            ended = false
        }
        return true
    }

    @Synchronized fun cancel() {
        active = false
        remote = null
        gate = AudioStatusGate()
        ended = true
    }

    /** Returns only changed display evidence; local progress never supplies a TV playback head. */
    @Synchronized fun merge(candidateOwner: Any, candidateRequest: Long, candidateGeneration: Long,
                            source: Source, text: String): String? {
        if (!active || ended || candidateOwner !== owner || candidateRequest != request ||
            candidateGeneration != generation) return null
        val status = text.removePrefix("DEBUG_UDP_").removePrefix("DEBUG_AAC_")
        if (source == Source.LOCAL && status == "PLAYBACK_HEAD_ADVANCING_UNVERIFIED_AUDIBLE") return null
        val terminal = AudioStatusGate.terminal(status) || status in setOf("CLOSED", "ENDED", "CANCELLED", "INVALIDATED")
        if (source == Source.REMOTE) remote = text
        val merged = if (terminal || source == Source.REMOTE) text else remote ?: text
        if (!gate.accept(request, generation, merged)) return null
        if (terminal) ended = true
        return merged
    }
}
