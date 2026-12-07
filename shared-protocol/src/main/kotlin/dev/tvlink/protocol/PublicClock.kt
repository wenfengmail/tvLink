package dev.tvlink.protocol

/** Debug one-shot slot clock and bounded challenge state. No Android or media clock dependencies. */
object PublicClock {
    const val SCOPE = "qualified-live-1"
    const val PATH = "probe016/$SCOPE"
    const val FOCUS_SCOPE = "qualified-live-focus-1"
    const val EXTRA = "dev.tvlink.PUBLIC_CLOCK_SELECTION"
    const val FOCUS_EXTRA = "dev.tvlink.PUBLIC_CLOCK_FOCUS_SELECTION"
    const val FUNCTIONAL_SCOPE = "functional-live-r2"
    const val FUNCTIONAL_EXTRA = "dev.tvlink.PUBLIC_CLOCK_FUNCTIONAL_SELECTION"
    const val FUNCTIONAL_R3_SCOPE = "functional-live-r3"
    const val FUNCTIONAL_R3_EXTRA = "dev.tvlink.PUBLIC_CLOCK_FUNCTIONAL_R3_SELECTION"
    const val FUNCTIONAL_R4_SCOPE = "functional-live-r4"
    const val FUNCTIONAL_R4_EXTRA = "dev.tvlink.PUBLIC_CLOCK_FUNCTIONAL_R4_SELECTION"
    const val STALLFIX_SCOPE = "functional-live-stallfix"
    const val STALLFIX_EXTRA = "dev.tvlink.PUBLIC_CLOCK_FUNCTIONAL_STALLFIX_SELECTION"
    const val STALLFIX_FIX_EXTRA = "dev.tvlink.PUBLIC_CLOCK_STALLFIX_BUILD"
    const val STALLFIX_FIX_ID = "START-STALL-001-FIX-TCP-WINDOW-V1"

    internal val scopesByExtra = mapOf(EXTRA to SCOPE, FOCUS_EXTRA to FOCUS_SCOPE,
        FUNCTIONAL_EXTRA to FUNCTIONAL_SCOPE, FUNCTIONAL_R3_EXTRA to FUNCTIONAL_R3_SCOPE,
        FUNCTIONAL_R4_EXTRA to FUNCTIONAL_R4_SCOPE, STALLFIX_EXTRA to STALLFIX_SCOPE)

    fun path(scope: String): String? = if (scope in scopesByExtra.values) "probe016/$scope" else null

    fun hasWallFocus(scope: String?) = scope != null && scope != SCOPE && path(scope) != null

    const val PEER_HINT_EXTRA = "dev.tvlink.PUBLIC_CLOCK_PEER_HINT"
    const val BUDGET_MS = 120_000L
    const val ARM_FRESH_MS = 5_000L
    const val OLD_SELECTION = "5c6e6fe6615921f41539448e9b4c2046"
    const val OLD_SESSION = "CDDA8C49D8B52FD3"
    private val sha = Regex("[0-9a-f]{64}")
    private val positive = Regex("[1-9][0-9]{0,15}")

    data class Binding(val row: String, val local: String, val peer: String, val wallEnd: Long,
                       val elapsedEnd: Long, val candidate: String, val scope: String) {
        fun remaining(elapsed: Long, wall: Long): Long {
            if (elapsed !in 1..9999999999999999L || wall !in 1..9999999999999999L) return 0
            val elapsedLeft = elapsedEnd - elapsed
            val wallLeft = wallEnd - wall
            return if (elapsedLeft in 1..BUDGET_MS && wallLeft in 1..BUDGET_MS) minOf(elapsedLeft, wallLeft) else 0
        }
    }

    private fun ipv4(value: String): Boolean {
        val parts = value.split('.')
        return parts.size == 4 && parts.all { p -> p.toIntOrNull()?.let { it in 0..255 && it.toString() == p } == true } &&
            parts[0].toInt() in 1..223 && parts[0] != "127" && value != "169.254.0.0"
    }

    fun parse(row: String, selection: String, role: VisibleControl.Role, scope: String = SCOPE): Binding? {
        if (path(scope) == null || !VisibleControl.tokenPattern.matches(selection) ||
            selection in setOf(OLD_SELECTION, VisibleControl.OLD_SELECTION)) return null
        val f = row.split(' ')
        if (f.size != 8 || f.take(3) != listOf(scope, selection, role.label) ||
            !ipv4(f[3]) || !ipv4(f[4]) || f[3] == f[4] || !positive.matches(f[5]) ||
            !positive.matches(f[6]) || !sha.matches(f[7])) return null
        return Binding(row, f[3], f[4], f[5].toLong(), f[6].toLong(), f[7], scope)
    }

    data class State(val live: Boolean, val armed: Boolean, val media: Boolean, val ended: Boolean,
                     val request: Long, val ready: Boolean)

    // All access is serialized by AppVisibleControl's monitor. A failed publication cannot authorize arm.
    class Challenge {
        private val used = HashSet<String>()
        private var attemptedAt: Long? = null
        private var publishedAt: Long? = null
        private var ended = false

        fun begin(nonce: String, elapsed: Long): Boolean {
            if (ended || !VisibleControl.tokenPattern.matches(nonce) || used.size >= BUDGET_MS / 500 || elapsed <= 0 ||
                attemptedAt?.let { elapsed - it < 500 } == true || !used.add(nonce)) return false
            attemptedAt = elapsed
            publishedAt = null
            return true
        }

        fun published(elapsed: Long) {
            if (!ended && attemptedAt?.let { elapsed - it in 0..1000 } == true) publishedAt = elapsed
        }

        fun fresh(elapsed: Long) = !ended && publishedAt?.let { elapsed - it in 0..ARM_FRESH_MS } == true

        fun end() {
            ended = true
            publishedAt = null
        }
    }
}
