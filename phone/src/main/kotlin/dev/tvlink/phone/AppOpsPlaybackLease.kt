package dev.tvlink.phone

/** Pure recovery model. No Android write adapter is provided or authorized. */
internal object AppOpsPlaybackLease {
    // Actual independently signed project fixture; task shorthand dev.tvlink.source is not installed.
    const val PACKAGE = "dev.tvlink.testsource"
    const val LEASE_MS = 8000L
    const val WRITE_ENABLED = false
    enum class Mode { ABSENT, DEFAULT, ALLOWED, IGNORED, ERRORED, FOREGROUND, UNKNOWN }
    fun mode(raw: Int?): Mode = when (raw) {
        null -> Mode.ABSENT; 0 -> Mode.ALLOWED; 1 -> Mode.IGNORED; 2 -> Mode.ERRORED
        3 -> Mode.DEFAULT; 4 -> Mode.FOREGROUND; else -> Mode.UNKNOWN
    }
    data class Admission(val debug: Boolean, val optIn: Boolean, val claim: Boolean,
        val paired: Boolean, val authorized: Boolean, val current: Boolean,
        val source: Boolean, val fixture: Boolean, val signature: Boolean,
        val independentTask: Boolean, val captureEligible: Boolean, val packageName: String,
        val uid: Int, val sharedUid: Boolean)
    fun admit(a: Admission) = a.debug && a.optIn && a.claim && a.paired && a.authorized &&
        a.current && a.source && a.fixture && a.signature && a.independentTask &&
        a.captureEligible && a.packageName == PACKAGE && a.uid >= 10000 && !a.sharedUid
    data class Snapshot(val uid: Int, val packageRaw: Int?, val uidRaw: Int?, val complete: Boolean)
    fun prepareAllowed(a: Admission, s: Snapshot): Boolean = admit(a) && s.complete &&
        s.uid == a.uid && mode(s.uidRaw) in setOf(Mode.ABSENT, Mode.DEFAULT) &&
        mode(s.packageRaw) in setOf(Mode.DEFAULT, Mode.ALLOWED)
    // Missing raw entry is intentionally blocked: setMode(DEFAULT) is not proven to restore its shape.
    data class Journal(val packageName: String, val uid: Int, val rawMode: Int,
        val ownerEpoch: Long, val incarnation: Long, val deadlineMs: Long)
    enum class State { PREPARED, APPLIED, RESTORING, RESTORED, FAILED }
    enum class End { NORMAL, WALL, AUDIO_STOP, CANCEL, TIMER, CLOSE, OWNER_DEATH, EXCEPTION, RESTART }
    /** Implemented only by local test fakes. An ambiguous write is never replayed. */
    interface Port {
        fun save(journal: Journal): Boolean
        fun read(): Snapshot
        fun write(rawMode: Int)
        fun current(ownerEpoch: Long, incarnation: Long): Boolean
        fun clear(): Boolean
    }
    class Lease private constructor(val journal: Journal, private val port: Port) {
        var state = State.PREPARED; private set
        var failure: String? = null; private set
        private var attempted = false
        private var persisted = false
        private var mutationAttempted = false
        private fun fail(reason: String): State { failure = reason; state = State.FAILED; return state }
        @Synchronized fun apply(nowMs: Long): State {
            if (attempted || state != State.PREPARED) return state
            attempted = true
            if (nowMs >= journal.deadlineMs || !port.current(journal.ownerEpoch, journal.incarnation))
                return fail("STALE_OR_EXPIRED")
            try {
                val before = port.read()
                if (!safe(before) || before.packageRaw != journal.rawMode) return fail("PREWRITE_CHANGED")
                if (!port.save(journal)) return fail("JOURNAL_FAILED")
                persisted = true
                val prewrite = port.read()
                if (!port.current(journal.ownerEpoch, journal.incarnation) || !safe(prewrite) ||
                    prewrite.packageRaw != journal.rawMode) return restore(End.CANCEL)
                // This pure model must never be connected to an Android writer without a new gate.
                mutationAttempted = true
                port.write(1)
                val after = port.read()
                if (!safe(after) || after.packageRaw != 1 ||
                    !port.current(journal.ownerEpoch, journal.incarnation)) {
                    failure = "APPLY_READBACK_MISMATCH"
                    return restore(End.EXCEPTION)
                }
                state = State.APPLIED
                return state
            } catch (_: Exception) {
                failure = "APPLY_RESULT_UNKNOWN"
                if (!persisted) return fail("PREWRITE_OR_JOURNAL_FAILED")
                return restore(End.EXCEPTION)
            }
        }
        private fun safe(s: Snapshot) = s.complete && s.uid == journal.uid &&
            mode(s.uidRaw) in setOf(Mode.ABSENT, Mode.DEFAULT)
        @Synchronized fun tick(nowMs: Long): State =
            if (nowMs >= journal.deadlineMs) restore(End.TIMER) else state
        @Synchronized fun restore(@Suppress("UNUSED_PARAMETER") reason: End): State {
            if (state == State.RESTORED || state == State.FAILED) return state
            if (!persisted) { state = State.RESTORED; return state }
            state = State.RESTORING
            try {
                // Saved journal alone does not give ownership of a concurrent external IGNORED mode.
                if (!mutationAttempted) {
                    if (!port.clear()) return fail("JOURNAL_CLEAR_FAILED")
                    state = State.RESTORED
                    return state
                }
                val current = port.read()
                if (!safe(current)) return fail("UID_OR_OVERRIDE_CHANGED")
                if (current.packageRaw != journal.rawMode) {
                    if (current.packageRaw != 1) return fail("EXTERNAL_MODE_CONFLICT")
                    port.write(journal.rawMode)
                }
                val after = port.read()
                if (!safe(after) || after.packageRaw != journal.rawMode) return fail("RESTORE_READBACK_FAILED")
                if (!port.clear()) return fail("JOURNAL_CLEAR_FAILED")
                state = State.RESTORED
                return state
            } catch (_: Exception) { return fail("RESTORE_FAILED_JOURNAL_RETAINED") }
        }
        companion object {
            fun prepare(a: Admission, s: Snapshot, epoch: Long, incarnation: Long,
                nowMs: Long, port: Port): Lease? {
                if (!prepareAllowed(a, s) || epoch <= 0 || incarnation <= 0 || nowMs < 0 ||
                    nowMs > Long.MAX_VALUE - LEASE_MS) return null
                return Lease(Journal(PACKAGE, s.uid, s.packageRaw!!, epoch, incarnation, nowMs + LEASE_MS), port)
            }
        }
    }
}
