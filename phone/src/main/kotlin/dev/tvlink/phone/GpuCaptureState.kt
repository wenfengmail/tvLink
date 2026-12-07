package dev.tvlink.phone

/** One queued/running GPU job. Callback sequence is NOT a source picture identity. */
internal class GpuCaptureState(private val request: Long, private val nativeSource: Boolean = true) {
    enum class Callback { SCHEDULE, COALESCED, CLOSED, REQUEST }
    enum class Frame { ACCEPT, CLOSED, REQUEST, SIZE, ZERO, REVERSED, NOT_STARTED, SOURCE_GATE, PREPARE }
    private val gate = SourceFrameGate(request)
    private var active = true
    private var scheduled = false
    private var started = false
    private var preparing = false
    private var lastTimestamp = 0L
    private var lastTargetPtsUs = 0L
    private var claimed = 0L
    var sequence = 0L; private set
    var receiptNs = 0L; private set
    var coalesced = 0L; private set
    var late = 0L; private set
    var capturedUnique = 0L; private set
    var rejected = 0L; private set
    var unclaimed = 0L; private set
    var claimedReceiptNs = 0L; private set
    var sourceDecision = SourceFrameGate.Decision.NO_BOUNDARY; private set

    @Synchronized fun callback(id: Long, ns: Long): Callback {
        if (!active) { late++; return Callback.CLOSED }
        if (id != request || request <= 0 || ns <= 0) { late++; return Callback.REQUEST }
        sequence++; receiptNs = ns
        if (scheduled) { coalesced++; return Callback.COALESCED }
        scheduled = true
        return Callback.SCHEDULE
    }

    @Synchronized fun claim(): Long {
        if (!active || !scheduled || claimed == sequence) return 0
        unclaimed += (sequence - claimed - 1).coerceAtLeast(0)
        claimed = sequence
        claimedReceiptNs = receiptNs
        return claimed
    }

    @Synchronized fun finish(): Boolean {
        if (active && sequence > claimed) return true
        scheduled = false
        return false
    }

    @Synchronized fun prepare(id: Long): Boolean {
        if (!nativeSource || !active || started || preparing || request <= 0 || id != request) return false
        preparing = true
        return true
    }

    @Synchronized fun start(id: Long, boundary: LongArray): Boolean {
        if (!nativeSource || !active || started || !gate.bind(id, boundary)) return false
        preparing = false
        started = true
        return true
    }

    @Synchronized fun startTarget(id: Long, ownerCurrent: Boolean): Boolean {
        if (nativeSource || !active || started || request <= 0 || id != request || !ownerCurrent) return false
        preparing = false
        started = true
        return true
    }

    @Synchronized fun frame(id: Long, timestampNs: Long, nowNs: Long, width: Int, height: Int): Frame {
        val result = when {
            !active -> Frame.CLOSED
            id != request -> Frame.REQUEST
            width != 1920 || height != 1080 -> Frame.SIZE
            timestampNs <= 0 -> Frame.ZERO
            timestampNs <= lastTimestamp -> Frame.REVERSED
            else -> {
                lastTimestamp = timestampNs
                capturedUnique++
                if (preparing) {
                    if (timestampNs > nowNs || timestampNs / 1000 <= lastTargetPtsUs) Frame.SOURCE_GATE
                    else { lastTargetPtsUs = timestampNs / 1000; Frame.PREPARE }
                } else if (!started) Frame.NOT_STARTED
                else if (!nativeSource) {
                    if (timestampNs > nowNs || timestampNs / 1000 <= lastTargetPtsUs) Frame.SOURCE_GATE
                    else { lastTargetPtsUs = timestampNs / 1000; Frame.ACCEPT }
                } else {
                    // Qualification uses the same conservative microsecond boundary as codec output.
                    // eglPresentationTime receives the original ns, without reconstruction/offset.
                    sourceDecision = if (lastTargetPtsUs > 0 && timestampNs / 1000 <= lastTargetPtsUs)
                        SourceFrameGate.Decision.REVERSED else gate.accept(id, timestampNs / 1000, nowNs)
                    if (sourceDecision == SourceFrameGate.Decision.ACCEPT) Frame.ACCEPT else Frame.SOURCE_GATE
                }
            }
        }
        if (result != Frame.ACCEPT && result != Frame.PREPARE) rejected++
        return result
    }

    @Synchronized fun cancel() {
        if (active) unclaimed += sequence - claimed
        active = false; started = false; preparing = false; gate.close()
    }

    @Synchronized fun totals() = longArrayOf(sequence,coalesced,capturedUnique,rejected,unclaimed,late)
}

/** Retain a failed/pending GPU owner across PhoneProbeSession replacement. Identity, not equality. */
internal class GpuCaptureLease<T : Any> {
    private var owner: T? = null
    @Synchronized fun idle() = owner == null
    @Synchronized fun claim(candidate: T): Boolean {
        if (owner != null) return false
        owner = candidate
        return true
    }
    @Synchronized fun release(candidate: T, threadTerminated: Boolean, callbacksDrained: Boolean, cleanupSucceeded: Boolean): Boolean {
        if (owner !== candidate || !threadTerminated || !callbacksDrained || !cleanupSucceeded) return false
        owner = null
        return true
    }
}

/** Encoder-owner observations only; query START time prevents a slow Binder from renewing old evidence. */
internal class GpuOwnerSnapshot(private val maxAgeNs: Long) {
    private var observedNs = -1L
    private var revoked = false
    @Synchronized fun refresh(queryStartNs: Long, eligible: Boolean) {
        if (!eligible || queryStartNs < 0 || queryStartNs < observedNs) { revoke(); return }
        if (!revoked) observedNs = queryStartNs
    }
    @Synchronized fun live(nowNs: Long): Boolean = !revoked && observedNs >= 0 &&
        nowNs >= observedNs && nowNs - observedNs < maxAgeNs
    @Synchronized fun revoke() { revoked = true; observedNs = -1L }
}

/** Only the bound GPU thread may mutate/release GL; callback and cancellation state remain atomic. */
internal class GpuThreadOwner {
    private var thread: Thread? = null
    @Synchronized fun bind() {
        check(thread == null || thread === Thread.currentThread()) { "GPU thread ownership changed" }
        thread = Thread.currentThread()
    }
    @Synchronized fun checkCurrent() { check(thread === Thread.currentThread()) { "Wrong GPU owner thread" } }
}
