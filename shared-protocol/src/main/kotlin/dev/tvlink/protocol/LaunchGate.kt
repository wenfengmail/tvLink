package dev.tvlink.protocol

/** Single-owner state, called on the same thread as session and frame callbacks. */
class LaunchGate {
    class Request internal constructor()
    enum class State { DISCONNECTED, IDLE, WAITING_FOR_FRAME, ACTIVE }

    var state = State.DISCONNECTED
        private set
    private var current: Request? = null

    fun connect() {
        if (state == State.DISCONNECTED) state = State.IDLE
    }

    fun begin(): Request? {
        if (state != State.IDLE) return null
        return Request().also {
            current = it
            state = State.WAITING_FOR_FRAME
        }
    }

    fun firstFrame(request: Request): Boolean {
        if (request !== current || state != State.WAITING_FOR_FRAME) return false
        state = State.ACTIVE
        return true
    }

    fun cancel() {
        current = null
        if (state != State.DISCONNECTED) state = State.IDLE
    }

    fun disconnect() {
        current = null
        state = State.DISCONNECTED
    }
}
