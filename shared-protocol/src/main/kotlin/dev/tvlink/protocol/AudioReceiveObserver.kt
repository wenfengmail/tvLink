package dev.tvlink.protocol

/** Receive-owner reservation; diagnostics never control media. */
interface AudioReceiveObserver {
    val active: Boolean
    fun beginAttempt(attempt: Long): Boolean
    fun endAttempt(row: LongArray): Boolean
    companion object { const val WIDTH=19 }
}
