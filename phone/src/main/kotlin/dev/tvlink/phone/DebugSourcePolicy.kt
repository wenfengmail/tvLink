package dev.tvlink.phone

import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo

/** Separate qualification; never enters the third-party resolver. */
internal object DebugSourcePolicy {
    const val PACKAGE = "dev.tvlink.testsource"
    const val ACTIVITY = "$PACKAGE.SourceActivity"
    const val COMPONENT = "$PACKAGE/$ACTIVITY"
    const val DEBUG_SIGNER = "27a146fe64196d9844c613f193ecbc2a435b711f86df5b2b048d72b0690e87a2"

    fun callerAllowed(debug: Boolean, caller: Int, phoneUid: Int) = debug && phoneUid >= 10_000 && caller == phoneUid

    fun resolve(debug: Boolean, entry: SessionTaskPolicy.Entry, launcher: Boolean,
                phoneUid: Int, phoneSigners: Set<String>, sourceSigners: Set<String>): SessionTaskPolicy.Launch? {
        if (!debug || !launcher || entry.component != COMPONENT || entry.uid < 10_000 || entry.uid == phoneUid ||
            phoneUid < 10_000 || phoneSigners != setOf(DEBUG_SIGNER) || sourceSigners != phoneSigners ||
            entry.applicationFlags and ApplicationInfo.FLAG_DEBUGGABLE == 0 ||
            entry.applicationFlags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0 ||
            !entry.enabled || !entry.exported || entry.launchMode != ActivityInfo.LAUNCH_MULTIPLE ||
            entry.documentMode != ActivityInfo.DOCUMENT_LAUNCH_NONE || entry.target != null || entry.canReparent ||
            entry.relinquishesIdentity || entry.permission != null) return null
        return SessionTaskPolicy.Launch(PACKAGE, COMPONENT, COMPONENT)
    }
}

/** Each launched target owns a new gate; stale callbacks cannot activate its successor. */
internal class SourcePostGate(private val uid: Int, private val display: Int) {
    @Volatile private var active = true
    private var lastReceipt = 0L
    private var lastPost = 0L
    private var lastSlot = -1L
    private var postCount = 0L
    private var times: LongArray? = null
    @Volatile var ready = false
        private set

    @Synchronized fun post(caller: Int, targetDisplay: Int, width: Int, height: Int, hzMilli: Int,
                           slot: Long, vsyncNs: Long, postNs: Long, endNs: Long = vsyncNs + 1_800_000_000_000L,
                           receiptNs: Long = postNs): Boolean {
        if (!active || ready || caller != uid || display <= 0 || targetDisplay != display ||
            width != 1920 || height != 1080 || hzMilli !in 59_801..60_199 ||
            slot !in 0..107_999 || vsyncNs <= 0 || postNs < vsyncNs ||
            postNs - vsyncNs > 1_000_000_000L || receiptNs < postNs || receiptNs - postNs > 1_000_000_000L ||
            endNs <= postNs || endNs - postNs > 1_800_000_000_000L) return false
        times = longArrayOf(2, slot, vsyncNs, postNs, endNs, receiptNs)
        lastReceipt = receiptNs
        lastPost = postNs
        lastSlot = slot
        postCount = 1
        ready = true
        return true
    }

    // A private callback Binder is minted per Target/owner; no callback can address another request.
    @Synchronized fun heartbeat(caller: Int, targetDisplay: Int, slot: Long, count: Long,
                                postNs: Long, receiptNs: Long): Boolean {
        if (caller != uid || targetDisplay != display) return false
        if (!live(receiptNs) || slot <= lastSlot || slot !in 0..107_999 || count <= postCount ||
            count > slot + 1 || postNs <= lastPost || postNs > receiptNs ||
            receiptNs - postNs > TIMEOUT_NS || postNs >= checkNotNull(times)[4] ||
            receiptNs - lastReceipt < MIN_HEARTBEAT_NS) { close(); return false }
        lastSlot = slot; postCount = count; lastReceipt = receiptNs; lastPost = postNs
        return true
    }

    @Synchronized fun terminal(caller: Int, targetDisplay: Int): Boolean {
        if (caller != uid || targetDisplay != display) return false
        close()
        return true
    }

    @Synchronized fun live(nowNs: Long): Boolean {
        if (!active || !ready) return false
        if (nowNs < lastReceipt || nowNs - lastReceipt >= TIMEOUT_NS || nowNs >= checkNotNull(times)[4]) close()
        return active && ready
    }

    /** 0 awaiting first post; 1 live; 2 terminal. Terminal is irreversible. */
    @Synchronized fun state(nowNs: Long): Int = if (!active) 2 else if (!ready) 0 else if (live(nowNs)) 1 else 2

    companion object {
        const val TIMEOUT_NS = 1_000_000_000L
        const val MIN_HEARTBEAT_NS = 100_000_000L
    }

    @Synchronized fun boundary(): LongArray = if (active && ready) times!!.copyOf() else longArrayOf()

    @Synchronized fun close() { active = false; ready = false; times = null }
}
