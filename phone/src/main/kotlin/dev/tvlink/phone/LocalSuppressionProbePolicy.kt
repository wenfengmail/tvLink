package dev.tvlink.phone

/** Observation only. No player mutation is authorized by this policy. */
internal object LocalSuppressionProbePolicy {
    data class Admission(val debug: Boolean, val optIn: Boolean, val claimed: Boolean,
        val paired: Boolean, val authorized: Boolean, val audioOn: Boolean,
        val defaultPcm: Boolean, val current: Boolean)
    fun admit(a: Admission) = a.debug && a.optIn && a.claimed && a.paired &&
        a.authorized && a.audioOn && a.defaultPcm && a.current

    fun eligible(targetUid: Int, clientUid: Int, playerId: Int, active: Boolean,
        usage: Int, capturePolicy: Int, proxy: Boolean): Boolean =
        targetUid >= 10000 && clientUid == targetUid && playerId > 0 && active &&
            usage in setOf(0, 1, 14) && capturePolicy == 1 && proxy

    // A method signature or an unused guessed ID cannot prove atomic non-collision,
    // actual allocated ID or restore. Never turn observation into an action permit.
    fun suppressionSupported(): Boolean = false
}
