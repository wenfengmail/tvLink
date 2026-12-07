package dev.tvlink.protocol

import java.io.File
import java.util.concurrent.CompletableFuture

/** Only fixed categories and numeric session identity; no payload or exception text. */
class TerminalReceipt(private val file: File?, private val log: (String) -> Unit) {
    enum class Stage { STOP, INTENT, MEDIA_CLOSE, CLEANUP, COMPLETE_RETURN, CONTROL_READ, CONTROL_WRITE, VIDEO_READ, EOF_CLASSIFICATION, DECODER_RELEASE, CLOSE }
    enum class Reason { NORMAL, FAILURE, ATTEMPT, SUCCESS, SKIPPED, SESSION_CLOSED, CLOSED, SESSION_FAILURE, AUTHORIZATION_LOST, CLEANUP_FAILURE, CLEANUP_TIMEOUT, EVIDENCE_UNAVAILABLE, PENDING_CONTROL }
    enum class Error { NONE, EOF, CANCELLED, TIMEOUT, IO, STATE, OTHER }
    private val events = ArrayDeque<String>()
    private var terminal: String? = null
    @Synchronized fun record(session: String?, request: Long, stage: Stage, reason: Reason,
                             error: Throwable? = null, closed: Boolean = false) {
        val id = session?.takeIf { it.matches(Regex("[0-9A-F]{32}")) }
        val row = "{\"session\":${id?.let { "\"$it\"" } ?: "null"},\"request\":$request," +
            "\"stage\":\"$stage\",\"reason\":\"$reason\",\"errorclass\":\"${classify(error)}\",\"closed\":$closed,\"ns\":${System.nanoTime()}}"
        if (stage == Stage.CLOSE && terminal == null) terminal = row
        if (events.size == 32) events.removeFirst()
        events.addLast(row)
        log(row)
        if (file != null) try {
            val tmp = File(file.parentFile, "last-terminal.json.tmp")
            tmp.writeText("{\"terminal\":${terminal ?: "null"},\"events\":[${events.joinToString(",")}]}")
            check(tmp.renameTo(file))
        } catch (_: Exception) { log("receipt_write=FAILURE") }
    }
    companion object {
        fun classify(error: Throwable?): Error = when (error) {
            null -> Error.NONE
            is java.io.EOFException -> Error.EOF
            is java.util.concurrent.CancellationException -> Error.CANCELLED
            is java.net.SocketTimeoutException, is java.util.concurrent.TimeoutException -> Error.TIMEOUT
            is java.io.IOException -> Error.IO
            is IllegalStateException -> Error.STATE
            else -> Error.OTHER
        }
        /** getNow throws on cancelled/exceptional futures. Completed success is immutable. */
        fun <T> discardOffer(future: CompletableFuture<T>, erase: (T) -> Unit) {
            try { if (future.isDone && !future.isCompletedExceptionally) future.getNow(null)?.let(erase) }
            finally { future.cancel(false) }
        }
    }
}
