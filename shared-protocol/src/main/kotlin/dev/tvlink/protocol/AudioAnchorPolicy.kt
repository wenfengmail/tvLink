package dev.tvlink.protocol

/** Relative arrival drift only; queue age and write deadlines remain independent. */
object AudioAnchorPolicy {
    enum class Action { PASS, REBASE_NEGATIVE, RESET_LATE }

    fun decide(errorNs: Long): Action = when {
        errorNs < -AudioPcm.MAX_AGE_NS -> Action.REBASE_NEGATIVE
        errorNs > AudioPcm.MAX_AGE_NS -> Action.RESET_LATE
        else -> Action.PASS
    }
}
