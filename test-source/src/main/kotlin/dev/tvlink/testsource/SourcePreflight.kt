package dev.tvlink.testsource

/** 一次身份、一次固定准备段；后续新回调真实 post 成功后，才提交该回调的真实 vsync 原点。 */
internal class SourcePreflight {
    enum class Phase { NEW, PREPARING, ARMED, FORMAL, TERMINAL }
    enum class Action { NONE, PREPARE, FIRST_FORMAL, FORMAL, STOP }
    var phase = Phase.NEW
        private set
    var startNs = -1L
        private set
    var deadlineNs = -1L
        private set
    var originNs = -1L
        private set
    var preparedPosts = 0L
        private set
    private var identity = -1L
    private var lastNow = -1L
    private var lastCallbackNow = -1L
    private var lastVsync = -1L
    private var armedVsync = -1L
    private var pendingVsync = -1L
    private var lastPreparedVsync = -1L

    fun start(owner: Long, now: Long, qualified: Boolean): Boolean {
        if (phase != Phase.NEW) return false
        if (!qualified || owner < 0 || now < 0 || now > Long.MAX_VALUE - PREPARATION_NS) {
            terminate(); return false
        }
        identity = owner; startNs = now; deadlineNs = now + PREPARATION_NS
        lastNow = now; lastCallbackNow = now; phase = Phase.PREPARING
        return true
    }

    fun frame(owner: Long, vsync: Long, now: Long, qualified: Boolean): Action {
        if (phase == Phase.TERMINAL) return Action.STOP
        if (phase == Phase.NEW) return Action.NONE
        if (!qualified || owner != identity || now < lastNow || vsync < 0 || vsync < lastVsync || vsync > now ||
            now - lastCallbackNow >= PREPARATION_NS) {
            terminate(); return Action.STOP
        }
        lastNow = now; lastCallbackNow = now
        if (vsync == lastVsync) return Action.NONE
        lastVsync = vsync
        return when (phase) {
            Phase.PREPARING -> if (now < deadlineNs) Action.PREPARE else {
                if (preparedPosts == 0L) { terminate(); Action.STOP }
                else { phase = Phase.ARMED; armedVsync = vsync; Action.NONE }
            }
            Phase.ARMED -> if (vsync > armedVsync && vsync >= deadlineNs) {
                pendingVsync = vsync; Action.FIRST_FORMAL
            } else Action.NONE
            Phase.FORMAL -> Action.FORMAL
            else -> Action.STOP
        }
    }

    fun preparedPost(vsync: Long, postedAt: Long, qualified: Boolean): Boolean {
        if (phase != Phase.PREPARING) return false
        if (!qualified || vsync != lastVsync || vsync <= lastPreparedVsync || postedAt < lastNow || postedAt < vsync || postedAt >= deadlineNs) {
            terminate(); return false
        }
        lastNow = postedAt; lastPreparedVsync = vsync; preparedPosts++
        return true
    }

    fun beginFormal(owner: Long, vsync: Long, postedAt: Long, qualified: Boolean): Boolean {
        if (phase != Phase.ARMED) return false
        if (!qualified || owner != identity || pendingVsync < deadlineNs || vsync != pendingVsync ||
            postedAt < lastNow || postedAt < vsync || postedAt > Long.MAX_VALUE - 1800 * SourceCadence.SECOND_NS) {
            terminate(); return false
        }
        originNs = vsync; lastNow = postedAt; phase = Phase.FORMAL
        return true
    }

    fun terminate() { phase = Phase.TERMINAL }

    companion object {
        const val PREPARATION_NS = 1_000_000_000L
        fun native60(displayId: Int, physicalWidth: Int, physicalHeight: Int, hz: Float,
                     surfaceWidth: Int, surfaceHeight: Int, viewWidth: Int, viewHeight: Int): Boolean =
            displayId > 0 && physicalWidth == 1920 && physicalHeight == 1080 &&
                kotlin.math.abs(hz - 60f) < 0.2f && surfaceWidth == 1920 && surfaceHeight == 1080 &&
                viewWidth == 1920 && viewHeight == 1080
    }
}
