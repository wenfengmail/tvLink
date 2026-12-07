package dev.tvlink.protocol

/** Public per-thread AUDIO only; caller must be inside the player worker. */
object AudioThreadPriority {
    const val AUDIO = -16
    const val UNAVAILABLE = Int.MIN_VALUE
    fun enabled(debug: Boolean, token: String?, flag: Boolean) =
        debug && flag && token?.matches(Regex("[0-9a-f]{32}")) == true
    data class Result(val tid: Int, val actual: Int, val applied: Boolean)
    fun apply(enabled: Boolean, tid: () -> Int, set: (Int) -> Unit, get: (Int) -> Int): Result? {
        if (!enabled) return null
        val id = try { tid() } catch (_: Exception) { return Result(-1, UNAVAILABLE, false) }
        val setOk = try { set(AUDIO); true } catch (_: Exception) { false }
        val actual = try { get(id) } catch (_: Exception) { UNAVAILABLE }
        return Result(id, actual, setOk && actual == AUDIO)
    }
}
