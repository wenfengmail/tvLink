package dev.tvlink.phone

/** Renewal only: platform state, not local audibility, determines legal playback capture. */
internal object SourceSessionCapturePolicy {
    const val STARTED = 2 // AudioPlaybackConfiguration.PLAYER_STATE_STARTED; adapter verifies it.
    data class Player(val uid: Int, val state: Int?, val policy: Int?, val usage: Int?)
    data class Decision(val eligible: Boolean, val target: Int, val started: Int, val allowed: Int,
                        val blocked: Int, val complete: Boolean)

    fun evaluate(uid: Int, players: List<Player>): Decision {
        var target=0; var started=0; var allowed=0; var blocked=0
        fun result(complete: Boolean) = Decision(complete && started>0 && blocked==0,
            target,started,allowed,blocked,complete)
        if(uid<0 || players.size>256) return result(false)
        for(p in players) {
            if(p.uid<0) return result(false) // Anonymous configurations cannot prove completeness.
            if(p.uid!=uid) continue
            target++
            if(p.state !in 0..4 || p.policy !in 1..3 || p.usage==null) return result(false)
            if(p.state!=STARTED) continue
            started++
            if(p.policy==1 && p.usage in setOf(0,1,14)) allowed++ else blocked++
        }
        return result(true)
    }
}
