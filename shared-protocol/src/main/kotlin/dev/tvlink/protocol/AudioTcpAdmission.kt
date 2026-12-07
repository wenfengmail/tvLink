package dev.tvlink.protocol

/** Evidence gate only; never controls audio lifetime. */
class AudioTcpAdmission(private val debug: Boolean, private val enabled: Boolean) {
    private val claimed = mutableSetOf<Triple<String, Long, Long>>()
    private var ended = false
    @Synchronized fun admit(authenticated: Boolean, session: String?, expectedSession: String?,
        request: Long, expectedRequest: Long, generation: Long, expectedGeneration: Long,
        current: Boolean): Boolean {
        if (!debug || !enabled || ended || !authenticated || !current || session == null ||
            session != expectedSession || request <= 0 || request != expectedRequest ||
            generation <= 0 || generation != expectedGeneration) return false
        return claimed.add(Triple(session, request, generation))
    }
    /** Called only after AudioOffer.connect or AudioListener accepted proof + AUDIO_BIND.
     * SecureLink construction requires authentication; null represents no authenticated peer.
     * A child transcript ID is deliberately not the parent control binding ID. */
    fun admitBound(peer: SecureLink?, parentSession: String?, expectedSession: String?,
        request: Long, expectedRequest: Long, generation: Long, expectedGeneration: Long,
        current: Boolean): Boolean = admit(peer != null, parentSession, expectedSession,
            request, expectedRequest, generation, expectedGeneration, current)
    @Synchronized fun close() { ended = true }
}
