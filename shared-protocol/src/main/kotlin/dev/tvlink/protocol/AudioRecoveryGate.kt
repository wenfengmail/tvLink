package dev.tvlink.protocol

/** One request and one offer admission per complete generation. Cancellation is irreversible
 * for that generation, including a local rebind failure before the next token is adopted. */
class AudioRecoveryGate {
    private var requested: MediaBinding? = null
    private var offered = false
    private var cancelledThrough = 0L
    @Synchronized fun request(token: MediaBinding, ownerCurrent: Boolean, inputReady: Boolean): Boolean {
        if (!ownerCurrent || token.generation <= cancelledThrough || requested == token ||
            (requested?.generation ?: 0) >= token.generation ||
            (token.generation > 1 && !inputReady)) return false
        requested = token; offered = false; return true
    }
    @Synchronized fun offer(token: MediaBinding, ownerCurrent: Boolean): Boolean {
        if (!ownerCurrent || !owns(token) || offered) return false
        offered = true; return true
    }
    @Synchronized fun owns(token: MediaBinding) = requested == token && token.generation > cancelledThrough
    @Synchronized fun cancel() { cancelledThrough = maxOf(cancelledThrough, requested?.generation ?: 0) }
}

/** Incarnation identity is independent of a reused target owner. A failed release retains
 * the slot, preventing overlapping policies even when the target has been removed. */
class AudioCaptureOwnership<O, T : Any> {
    private data class Slot<O,T>(val owner: O, val incarnation: O, val resource: T)
    private var slot: Slot<O,T>? = null
    @Synchronized fun reserve(owner: O, incarnation: O, create: () -> T): T {
        check(slot == null) { "AUDIO_CLEANUP_PENDING" }
        return create().also { slot=Slot(owner,incarnation,it) }
    }
    @Synchronized fun owned(owner: O, incarnation: O): T? = slot?.takeIf { it.owner==owner && it.incarnation==incarnation }?.resource
    @Synchronized fun released(resource: T, acknowledged: Boolean): Boolean {
        if(!acknowledged || slot?.resource!==resource)return false
        slot=null;return true
    }
}
