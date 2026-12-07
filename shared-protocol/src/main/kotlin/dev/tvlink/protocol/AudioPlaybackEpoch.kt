package dev.tvlink.protocol

/** Player-thread owned. Only a confirmed platform flush clears submitted frames. */
class AudioPlaybackEpoch {
    var epoch = 0L; private set
    var lifetimeSubmitted = 0L; private set
    var epochSubmitted = 0L; private set
    var resets = 0L; private set
    private var lastHead = -1L
    private var wraps = 0L
    fun transition(flushConfirmed: Boolean = false) {
        epoch++
        if (flushConfirmed) { epochSubmitted=0; resets++; lastHead=-1; wraps=0 }
    }
    fun submit(frames: Long) { require(frames>=0); lifetimeSubmitted+=frames; epochSubmitted+=frames }
    fun head(raw: Int): Long {
        val unsigned=raw.toLong() and 0xffffffffL
        if(lastHead>=0 && unsigned<lastHead) {
            if(lastHead-unsigned>0x80000000L) wraps++ else return -1
        }
        lastHead=unsigned
        return unsigned+(wraps shl 32)
    }
    fun queued(head: Long): Long = if(head>=0 && epochSubmitted>=head) epochSubmitted-head else -1
}
