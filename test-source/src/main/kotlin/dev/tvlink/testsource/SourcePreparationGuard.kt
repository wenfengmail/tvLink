package dev.tvlink.testsource

/** A native 60 Hz drawing budget before the unchanged preparation deadline. */
internal object SourcePreparationGuard {
    const val FRAME_BUDGET_NS = 16_666_667L
    enum class Decision { DRAW, SKIP, STOP }

    fun decide(startNs: Long, deadlineNs: Long, callbackNowNs: Long, nowNs: Long,
               preparedPosts: Long, qualified: Boolean): Decision {
        if (!qualified || startNs < 0 || startNs > Long.MAX_VALUE - SourcePreflight.PREPARATION_NS ||
            deadlineNs != startNs + SourcePreflight.PREPARATION_NS || callbackNowNs < startNs ||
            nowNs < callbackNowNs || preparedPosts < 0) return Decision.STOP
        if (nowNs >= deadlineNs || deadlineNs - nowNs <= FRAME_BUDGET_NS) {
            return if (preparedPosts > 0) Decision.SKIP else Decision.STOP
        }
        return Decision.DRAW
    }
}
