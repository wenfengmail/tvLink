package dev.tvlink.phone

/** Contains no identity, media or platform objects. Unknown is never a refusal. */
internal object AudioClassification {
    enum class Tri { TRUE, FALSE, UNKNOWN }
    fun tri(value: Boolean?) = when(value) { true -> Tri.TRUE; false -> Tri.FALSE; null -> Tri.UNKNOWN }
    data class Player(val positiveId: Tri, val active: Tri, val usageAllowed: Tri,
        val capturePolicy: Int?, val proxy: Tri) {
        val policyAllowed get() = tri(capturePolicy?.takeIf { it in 1..3 }?.let { it == 1 })
        val fields get() = listOf(positiveId, active, usageAllowed, policyAllowed, proxy)
    }
    class Summary {
        private val counts = Array(5) { IntArray(3) }
        private val policies = IntArray(4)
        private var targets = 0
        private var eligible = 0
        var complete = true
        fun add(p: Player) {
            targets++
            p.fields.forEachIndexed { i, v -> counts[i][v.ordinal]++ }
            policies[when(p.capturePolicy) { 1 -> 0; 2 -> 1; 3 -> 2; else -> 3 }]++
            if(p.fields.all { it == Tri.TRUE }) eligible++
            if(p.fields.any { it == Tri.UNKNOWN }) complete = false
        }
        fun render(partial: Boolean, returnsActualId: Boolean?): String {
            val names = listOf("idPositive", "active", "usageAllowed", "policyAllowed", "proxyAvailable")
            return "BLOCKED_ID_COLLISION_AND_RESTORE_UNPROVEN targetPlayers=$targets eligible=$eligible " +
                names.mapIndexed { i, name -> "$name.true=${counts[i][0]} $name.false=${counts[i][1]} $name.unknown=${counts[i][2]}" }.joinToString(" ") +
                " policy1=${policies[0]} policy2=${policies[1]} policy3=${policies[2]} policyUnknown=${policies[3]}" +
                " observedAtPhase=after_100_sent observation_complete=${if(complete && !partial) 1 else 0} partial=${if(partial) 1 else 0}" +
                " readOnly=1 mutation=0 returnsActualId=${tri(returnsActualId).name.lowercase()} displayAttributionUnproven=1 effectUnverified=1"
        }
    }
}

/** Per-incarnation monotonic one-shot gate, never reset by a chunk counter. */
internal class AudioClassificationOnce {
    private var consumed = false
    private var cancelled = false
    @Synchronized fun cancel() { cancelled = true }
    @Synchronized fun claim(sent: Long, admitted: Boolean, current: Boolean): Boolean {
        if(cancelled || consumed || !admitted || !current || sent < 100) return false
        consumed = true
        return true
    }
}
