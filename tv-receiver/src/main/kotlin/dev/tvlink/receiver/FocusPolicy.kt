package dev.tvlink.receiver

internal object FocusPolicy {
    fun currentWall(currentSession: Boolean, live: Boolean, request: Long): Boolean =
        currentSession && live && request == 0L

    fun cardEnabled(onWall: Boolean, allowed: Boolean, surfaceValid: Boolean): Boolean =
        onWall && allowed && surfaceValid

    fun requestFocus(onWall: Boolean, enabled: Boolean, shown: Boolean, focusable: Boolean,
                     inTouchMode: Boolean, focusableInTouchMode: Boolean, focused: Boolean): Boolean =
        onWall && enabled && shown && focusable && (!inTouchMode || focusableInTouchMode) && !focused

    fun canLaunch(onWall: Boolean, allowed: Boolean, idlePipeline: Boolean, surfaceValid: Boolean): Boolean =
        onWall && allowed && idlePipeline && surfaceValid
}
