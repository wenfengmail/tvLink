package dev.tvlink.phone

/** Runtime semantic restoration, separate from the retained first-round raw-shape model. */
internal object SourceAppOpsRuntimeLease {
    fun optIn(debug: Boolean, claimed: Boolean, source: Boolean, fixture: Boolean, audio: Boolean,
        paired: Boolean, authorized: Boolean, current: Boolean, pcm: Boolean): Boolean =
        debug && claimed && source && fixture && audio && paired && authorized && current && pcm
    fun baselineAllowed(sent: Long, nonzero: Long) = sent>=100 && nonzero>0
    data class Snapshot(val uid: Int, val signature: String, val packageMode: Int?, val uidMode: Int?, val defaultMode: Int, val complete: Boolean = true)
    data class Record(val uid: Int, val signature: String, val original: Int?, val defaultMode: Int,
        val owner: Long, val incarnation: Long, val generation: Long, val deadline: Long)
    interface Port {
        fun read(): Snapshot
        fun save(record: Record): Boolean
        fun clear(): Boolean
        fun write(mode: Int)
        fun current(): Boolean
        fun now(): Long
    }
    fun safe(s: Snapshot) = s.complete && s.uid >= 10000 && s.signature.isNotEmpty() &&
        s.defaultMode == 0 && (s.uidMode == null || s.uidMode == s.defaultMode)
    fun originalAllowed(s: Snapshot) = safe(s) && (s.packageMode == null || s.packageMode == 0 || s.packageMode == 3)
    fun restored(r: Record, s: Snapshot): Boolean = safe(s) && s.uid == r.uid && s.signature == r.signature &&
        s.defaultMode == r.defaultMode && if(r.original == null || r.original == r.defaultMode)
            s.packageMode == null || s.packageMode == r.defaultMode else s.packageMode == r.original
    class Lease(val record: Record, private val port: Port) {
        var status = "PREPARED"; private set
        private var attempted = false
        private var persisted = false
        private var mutationAttempted = false
        @Synchronized fun apply(): String {
            if(attempted) return status
            attempted = true
            try {
                val s = port.read()
                if(!originalAllowed(s) || s.uid != record.uid || s.signature != record.signature ||
                    s.packageMode != record.original || s.defaultMode != record.defaultMode || !port.current() || port.now() >= record.deadline)
                    return blocked("STALE_OR_CHANGED")
                if(!port.save(record)) return blocked("JOURNAL_FAILED")
                persisted = true
                val pre = port.read()
                if(!restored(record,pre) || !port.current() || port.now() >= record.deadline) return restore()
                // Never replay an ambiguous apply, including remote exceptions after mutation.
                mutationAttempted = true
                port.write(1)
                val post = port.read()
                if(!safe(post) || post.uid != record.uid || post.signature != record.signature || post.packageMode != 1 ||
                    !port.current() || port.now() >= record.deadline) return restore()
                status = "APPLIED_CAPTURE_EFFECT_UNVERIFIED"
                return status
            } catch(_: Exception) { return if(persisted) restore() else blocked("READ_OR_JOURNAL_UNKNOWN") }
        }
        private fun blocked(reason: String): String { status = "BLOCKED_$reason";return status }
        @Synchronized fun restore(): String {
            if(status == "RESTORED_READBACK") return status
            if(!persisted) { status="RESTORED_READBACK";return status }
            if(!mutationAttempted) {
                status=try {
                    val unchanged=restored(record,port.read())
                    if(!unchanged) "RECOVERY_PENDING_PREWRITE_EXTERNAL_CHANGED"
                    else if(port.clear()) "RESTORED_READBACK" else "RECOVERY_PENDING_JOURNAL"
                } catch(_: Exception) { "RECOVERY_PENDING_API_UNKNOWN" }
                return status
            }
            status = recover(record,port)
            return status
        }
        @Synchronized fun tick(): String = if(port.now() >= record.deadline) restore() else status
    }
    fun recover(r: Record, p: Port): String { return try {
        val s = p.read()
        if(!safe(s) || s.uid != r.uid || s.signature != r.signature || s.defaultMode != r.defaultMode)
            "RECOVERY_PENDING_IDENTITY_OR_UID_RULE" else {
            if(!restored(r,s)) {
                if(s.packageMode != 1) return "RECOVERY_PENDING_EXTERNAL_CONFLICT"
                p.write(r.original ?: r.defaultMode)
            }
            if(restored(r,p.read()) && p.clear()) "RESTORED_READBACK" else "RECOVERY_PENDING_READBACK_OR_JOURNAL"
        }
    } catch(_: Exception) { "RECOVERY_PENDING_API_UNKNOWN" } }
}
