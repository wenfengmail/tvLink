package dev.tvlink.testsource

import java.io.File
import java.util.UUID

/** Startup identity is independent of the formal SourceRunStore run. No post or ready claim. */
internal object SourceStartupEvidence {
    enum class Decision(val code: Int) { MAIN_LAB(1), DISPLAY_MISMATCH(2), NATIVE_PATTERN_ATTEMPT(3), SOURCE_ALLOCATION_FAILED(4) }
    enum class Error(val code: Int) { NONE(0), SECURITY(1), IO(2), STATE(3), ARGUMENT(4), UNKNOWN(5) }
    fun error(e: Exception): Error = when (e) {
        is SecurityException -> Error.SECURITY
        is java.io.IOException -> Error.IO
        is IllegalArgumentException -> Error.ARGUMENT
        is IllegalStateException -> Error.STATE
        else -> Error.UNKNOWN
    }
    // -1: absent/unsupported; -2: read failed. Neither is a guessed display or UID.
    fun read(value: () -> Int?): Int = try { value() ?: -1 } catch (_: Exception) { -2 }
    data class Snapshot(val expected: Int, val window: Int, val activity: Int, val context: Int,
                        val mode: Int, val uid: Int, val binderPresent: Int, val binderAlive: Int)
    fun write(files: File, snapshot: Snapshot, decision: Decision, error: Error = Error.NONE,
              newId: () -> String = { UUID.randomUUID().toString() }): File? = try {
        val id = newId()
        require(UUID.fromString(id).toString() == id)
        val root = File(files, "source-startup001")
        check(root.isDirectory || root.mkdir())
        val directory = File(root, "startup-$id")
        check(directory.mkdir())
        val out = File(directory, "startup.v1.json")
        check(out.createNewFile())
        out.writeText("{\"version\":1,\"startup_uuid\":\"$id\",\"expected_display\":${snapshot.expected}," +
            "\"window_display\":${snapshot.window},\"activity_display\":${snapshot.activity}," +
            "\"context_display\":${snapshot.context},\"mode\":${snapshot.mode},\"uid\":${snapshot.uid}," +
            "\"binder_present\":${snapshot.binderPresent},\"binder_alive\":${snapshot.binderAlive}," +
            "\"decision\":${decision.code},\"error\":${error.code}}\n", Charsets.US_ASCII)
        out
    } catch (_: Exception) { null }
}
