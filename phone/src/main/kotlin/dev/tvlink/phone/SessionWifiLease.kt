package dev.tvlink.phone

/** One attempt per session. The monitor makes close-first and acquire/close races deterministic. */
internal class SessionWifiLease(private val backend: Backend) {
    interface Backend { fun acquire(); fun release(); fun held(): Boolean }
    data class Gate(val debug: Boolean, val explicit: Boolean, val authenticated: Boolean,
        val authorized: Boolean, val wifi: Boolean, val vpn: Boolean, val sdk: Int)
    data class Result(val requested: Int, val acquireRc: Int, val held: Int, val closeReleased: Int)
    private var closed = false
    private var attempted = false
    private var cleanup = false
    @Synchronized fun acquire(g: Gate, current: () -> Boolean = { true }): Result? {
        if (closed || attempted || !g.debug || !g.explicit || !g.authenticated || !g.authorized ||
            !g.wifi || g.vpn || g.sdk < 29 || !current()) return null
        attempted = true
        cleanup = true
        return try {
            backend.acquire()
            if (!current()) { val released = close(); Result(1, 2, held(), released?.closeReleased ?: 0) }
            else Result(1, 0, held(), 0)
        } catch (_: Exception) {
            try { backend.release(); cleanup = false } catch (_: Exception) { }
            Result(1, 1, held(), 0)
        }
    }
    private fun held() = try { if (backend.held()) 1 else 0 } catch (_: Exception) { 0 }
    @Synchronized fun close(): Result? {
        if (closed) return null
        closed = true
        if (!attempted) return null
        var rc = 0
        if (cleanup) try { backend.release(); cleanup = false } catch (_: Exception) { rc = 1 }
        return Result(1, rc, held(), if (!cleanup) 1 else 0)
    }
}
