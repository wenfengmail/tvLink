package dev.tvlink.protocol

import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicReference

/** Bound to one request on one authenticated connection. Stop is terminal. */
class TargetReadiness(private val request: Long) {
    private enum class State { WAITING, READY, STOPPED }
    enum class InputResult { IGNORED, ACCEPTED, REJECTED }

    private val state = AtomicReference(State.WAITING)

    fun firstFrame(id: Long, nowMs: Long, deadlineMs: Long): Boolean =
        id == request && request > 0 && nowMs < deadlineMs && state.compareAndSet(State.WAITING, State.READY)

    fun ready(id: Long): Boolean = id == request && request > 0 && state.get() == State.READY

    fun stop() { state.set(State.STOPPED) }

    fun dispatch(id: Long, inject: () -> Boolean): InputResult {
        if (!ready(id)) return InputResult.IGNORED
        if (inject()) return InputResult.ACCEPTED
        stop()
        return InputResult.REJECTED
    }
}

class RequestScope {
    private var newest = 0L
    var active = 0L
        private set

    fun begin(id: Long): Boolean {
        if (active != 0L || id <= newest) return false
        active = id
        newest = id
        return true
    }

    fun accepts(id: Long) = id != 0L && id == active
    fun clear() { active = 0L }
}

enum class Control { DOWN, MOVE, UP, CANCEL, BACK, LEFT, RIGHT, SELECT }

data class TargetInput(val kind: Control, val x: Float = 0f, val y: Float = 0f) {
    fun encode(): ByteArray = ByteBuffer.allocate(9).put(kind.ordinal.toByte()).putFloat(x).putFloat(y).array()

    companion object {
        fun decode(bytes: ByteArray): TargetInput {
            require(bytes.size == 9)
            val buffer = ByteBuffer.wrap(bytes)
            val kind = Control.entries.getOrNull(buffer.get().toInt()) ?: error("Invalid control kind")
            val x = buffer.float
            val y = buffer.float
            require(x in 0f..1f && y in 0f..1f)
            return TargetInput(kind, x, y)
        }
    }
}

class TargetGesture {
    var down = false
        private set

    fun dispatch(displayId: Int, kind: Control, inject: (Control) -> Boolean): Boolean {
        val wasDown = down
        if (!accept(displayId, kind)) return false
        // A rejected/throwing injection may still have left a pointer down.
        var accepted = false
        try {
            accepted = inject(kind)
            return accepted
        } finally {
            if (!accepted) down = wasDown || kind == Control.DOWN
        }
    }

    fun cancel(displayId: Int, inject: (Control) -> Boolean): Boolean {
        if (!down) return true
        down = false
        return displayId > 0 && inject(Control.CANCEL)
    }

    fun accept(displayId: Int, kind: Control): Boolean {
        if (displayId <= 0) return false
        when (kind) {
            Control.DOWN -> if (down) return false else down = true
            Control.MOVE -> if (!down) return false
            Control.UP, Control.CANCEL -> if (!down) return false else down = false
            else -> if (down) return false
        }
        return true
    }
}
