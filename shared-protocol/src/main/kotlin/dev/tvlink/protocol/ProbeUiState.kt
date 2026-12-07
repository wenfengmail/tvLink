package dev.tvlink.protocol

/** Only accessed by the UI thread; the transport independently rejects stale input. */
class ProbeUiState {
    enum class Phase { DISCONNECTED, CONNECTING, WALL, WAITING, ACTIVE, EXITING }
    private var session: Any? = null
    private var newest = 0L
    var request = 0L
        private set
    var phase = Phase.DISCONNECTED
        private set
    val inputRequest get() = request.takeIf { phase == Phase.ACTIVE }

    fun connect(owner: Any) {
        session = owner
        newest = 0
        request = 0
        phase = Phase.CONNECTING
    }

    fun authenticated(owner: Any): Boolean {
        if (owner !== session || phase != Phase.CONNECTING) return false
        phase = Phase.WALL
        return true
    }

    fun start(owner: Any, id: Long): Boolean {
        if (owner !== session || phase != Phase.WALL || id <= newest) return false
        newest = id
        request = id
        phase = Phase.WAITING
        return true
    }

    fun ready(owner: Any, id: Long): Boolean {
        if (!owns(owner, id) || phase != Phase.WAITING) return false
        phase = Phase.ACTIVE
        return true
    }

    fun exiting(owner: Any, id: Long): Boolean {
        if (!owns(owner, id) || phase == Phase.EXITING) return false
        phase = Phase.EXITING
        return true
    }

    fun returned(owner: Any, id: Long): Boolean {
        if (!owns(owner, id)) return false
        request = 0
        phase = Phase.WALL
        return true
    }

    fun disconnect(owner: Any): Boolean {
        if (owner !== session) return false
        session = null
        request = 0
        phase = Phase.DISCONNECTED
        return true
    }

    private fun owns(owner: Any, id: Long) = owner === session && id > 0 && request == id
}

/** Captures the original destination at DOWN; no UP may be routed to a new request or session. */
class ProbeInputLatch {
    private var session: Any? = null
    private var request = 0L

    fun down(owner: Any, id: Long) {
        session = owner
        request = id
    }

    fun matches(owner: Any?, id: Long) = session != null && session === owner && request == id

    fun clear() {
        session = null
        request = 0
    }
}
