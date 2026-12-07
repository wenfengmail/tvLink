package dev.tvlink.protocol

/** Owner-thread admission only; waiting never takes an AU or restarts its receipt clock. */
object AacInputAdmission {
    enum class Decision { CLAIM, WAIT, CANCEL }

    fun decide(pendingCount: Int, current: Boolean): Decision {
        require(pendingCount in 0..AacFormat.QUEUE_SLOTS)
        return when {
            !current -> Decision.CANCEL
            pendingCount == AacFormat.QUEUE_SLOTS -> Decision.WAIT
            else -> Decision.CLAIM
        }
    }

    fun pendingFresh(receipts: Collection<Long>, nowNs: Long): Boolean = receipts.all {
        val age = nowNs - it
        age >= 0 && age < AudioPcm.MAX_AGE_NS
    }
}
