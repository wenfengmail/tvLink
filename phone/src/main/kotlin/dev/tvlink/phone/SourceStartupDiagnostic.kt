package dev.tvlink.phone

/** Observation only. Fixed codes, bounded writes, no exception text and no control decisions. */
internal class SourceStartupDiagnostic(private val sink: (Int, Int) -> Unit) {
    enum class Stage(val code: Int) {
        BEGIN(0), OFFER_CONNECT(1), CODEC_CONFIGURE(2), START(3), SHELL_LAUNCH(4),
        PREPARE_TERMINAL(5), BOUNDARY(6), CAPTURE(7), CONFIG(8), FIRST_FRAME(9)
    }
    enum class Failure(val code: Int) {
        NONE(0), SOURCE_TERMINAL(1), TIMEOUT(2), AUTH(3), SECURITY(4), IO(5),
        STATE(6), ARGUMENT(7), UNKNOWN(8), READ_FAILURE(9)
    }
    private val seen = BooleanArray(Stage.entries.size)
    private var failed = false
    var stage = Stage.BEGIN
        private set
    var observedFailure = Failure.NONE
    fun at(next: Stage) {
        if (failed || seen[next.ordinal]) return
        stage = next
        seen[next.ordinal] = true
        runCatching { sink(next.code, Failure.NONE.code) }
    }
    fun fail(error: Exception) {
        if (failed) return
        failed = true
        val kind = if (observedFailure != Failure.NONE) observedFailure else when (error) {
            is java.util.concurrent.TimeoutException -> Failure.TIMEOUT
            is SecurityException -> Failure.SECURITY
            is java.io.IOException -> Failure.IO
            is IllegalArgumentException -> Failure.ARGUMENT
            is IllegalStateException -> Failure.STATE
            else -> Failure.UNKNOWN
        }
        runCatching { sink(stage.code, kind.code) }
    }
}
