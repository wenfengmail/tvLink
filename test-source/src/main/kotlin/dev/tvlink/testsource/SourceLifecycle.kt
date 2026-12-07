package dev.tvlink.testsource

/** One Activity owns one immutable run, including a stop before its first post. */
internal class SourceLifecycle {
    var resumed = false
        private set
    var surface = false
        private set
    var started = false
        private set
    var reason = 0
        private set
    fun resume() { if (reason == 0) resumed = true }
    fun surfaceCreated() { if (reason == 0) surface = true }
    fun start(): Boolean {
        if (reason != 0 || started || !resumed || !surface) return false
        started = true
        return true
    }
    fun terminate(value: Int): Boolean {
        require(value in 1..7)
        if (reason != 0) return false
        reason = value; resumed = false; surface = false
        return true
    }
}
