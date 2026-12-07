package dev.tvlink.receiver

/** Control/video ordering only. An EOF never grants normal success without a bound intent. */
internal class ReturnAlignment(private val request: Long) {
    private var eofDeadlineNs: Long? = null
    var normal = false
        private set
    var failed = false
        private set
    var cleanupReceived = false
        private set
    val awaitingIntent get() = eofDeadlineNs != null && !normal && !failed
    fun allowsCallback(id: Long) = id == request && !normal && !failed && eofDeadlineNs == null && !cleanupReceived

    fun intent(id: Long, nowNs: Long): Boolean {
        if (id != request || normal || failed) return false
        if (eofDeadlineNs?.let { nowNs >= it } == true) return false
        normal = true
        return true
    }

    fun eof(id: Long, nowNs: Long): Boolean {
        if (id != request || normal || failed || eofDeadlineNs != null) return false
        eofDeadlineNs = nowNs + ALIGN_NS
        return true
    }

    fun expire(id: Long, nowNs: Long): Boolean {
        if (id != request || !awaitingIntent || nowNs < checkNotNull(eofDeadlineNs)) return false
        failed = true
        return true
    }

    fun cleanup(id: Long): Boolean {
        if (id != request || cleanupReceived) return false
        cleanupReceived = true
        return true
    }

    companion object { const val ALIGN_NS = 200_000_000L }
}
