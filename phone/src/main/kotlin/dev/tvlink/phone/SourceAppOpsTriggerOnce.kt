package dev.tvlink.phone

/** Pure one-shot admission. Caller serializes claim, worker publication and cancellation. */
internal class SourceAppOpsTriggerOnce {
    private var claimed = false
    private var cancelled = false
    fun claim(sent: Long, nonzero: Long, optedIn: Boolean, active: Boolean, current: Boolean): Boolean {
        if(claimed || cancelled || !optedIn || !active || !current ||
            !SourceAppOpsRuntimeLease.baselineAllowed(sent, nonzero)) return false
        claimed = true
        return true
    }
    fun cancel() { cancelled = true }
}
