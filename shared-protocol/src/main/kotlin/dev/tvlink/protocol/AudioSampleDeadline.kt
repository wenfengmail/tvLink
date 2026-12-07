package dev.tvlink.protocol
/** Local monotonic silence watchdog; independent of every video/control deadline. */
class AudioSampleDeadline(startNs: Long) {
    private var lastSampleNs=startNs
    fun sample(nowNs: Long) { lastSampleNs=nowNs }
    fun expired(nowNs: Long) = nowNs-lastSampleNs >= 2_000_000_000L
}
