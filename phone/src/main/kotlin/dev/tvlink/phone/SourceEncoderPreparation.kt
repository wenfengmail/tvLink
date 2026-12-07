package dev.tvlink.phone

/** The existing encoder thread owns startup, preparation dequeue and release, and formal output.
 * No queue or media admission occurs here. The deadline is minted once, never renewed by a post.
 */
internal class SourceEncoderPreparation(private val deadlineMs: Long) {
    private val owner = Thread.currentThread()
    private var started = false
    private var ended = false
    var discardedAus = 0L
        private set
    private fun owned() { check(Thread.currentThread() === owner && !ended) }

    fun <T> startAndLaunch(start: () -> Unit, launch: () -> T): T {
        owned(); check(!started)
        start(); started = true
        return launch()
    }

    fun awaitBoundary(active: () -> Boolean, authorized: () -> Boolean, nowMs: () -> Long,
                      terminal: () -> Boolean, ready: () -> Boolean, drain: () -> Unit): Boolean {
        owned(); check(started)
        while (active()) {
            check(authorized() && nowMs() < deadlineMs) { "No native source post" }
            check(!terminal()) { "Native source stopped before activation" }
            if (ready()) {
                // A Binder snapshot may take time or race cancellation. It cannot extend 8 seconds.
                if (!active()) return false
                check(authorized() && nowMs() < deadlineMs) { "No native source post" }
                return true
            }
            drain()
        }
        return false
    }

    fun discarded() { owned(); check(started); discardedAus++ }
    fun close() { check(Thread.currentThread() === owner); ended = true }
}
