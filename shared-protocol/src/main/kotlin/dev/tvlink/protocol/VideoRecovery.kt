package dev.tvlink.protocol

import java.io.Closeable
import java.nio.ByteBuffer
import java.util.ArrayDeque

/** AVC Annex-B or four-byte length-prefixed NALs. Flags alone never prove an IDR. */
object RecoveryVideo {
    const val VERSION = 2
    const val HEADER = 32
    enum class Kind { CONFIG, IDR, DELTA }
    fun nalTypes(bytes: ByteArray, offset: Int = 0): Set<Int> {
        require(offset >= 0 && offset < bytes.size)
        fun start(at: Int): Int = when {
            at + 3 <= bytes.size && bytes[at] == 0.toByte() && bytes[at+1] == 0.toByte() && bytes[at+2] == 1.toByte() -> 3
            at + 4 <= bytes.size && bytes[at] == 0.toByte() && bytes[at+1] == 0.toByte() && bytes[at+2] == 0.toByte() && bytes[at+3] == 1.toByte() -> 4
            else -> 0
        }
        val types = mutableSetOf<Int>()
        fun add(at: Int) {
            val head = bytes[at].toInt() and 255
            require(head and 128 == 0 && head and 31 in 1..23)
            types += head and 31
        }
        if (start(offset) != 0) {
            var at = offset
            while (at < bytes.size) {
                val prefix = start(at); require(prefix != 0 && at + prefix < bytes.size)
                add(at + prefix)
                var end = at + prefix + 1
                while (end < bytes.size && start(end) == 0) end++
                at = end
            }
        } else {
            var at = offset
            while (at < bytes.size) {
                require(at + 4 < bytes.size)
                val length = ByteBuffer.wrap(bytes, at, 4).int
                require(length > 0 && length <= bytes.size - at - 4)
                add(at + 4); at += 4 + length
            }
        }
        return types
    }
    fun kind(data: ByteArray, flags: Int): Kind {
        require(flags and (4 or 8) == 0) { "avc_eos_or_partial" }
        val types = nalTypes(data)
        if (flags and 2 != 0) {
            require((7 in types || 8 in types) && types.none { it in 1..5 })
            return Kind.CONFIG
        }
        require(types.any { it == 1 || it == 5 } && types.none { it in 2..4 })
        val idr = 5 in types
        require(!(idr && 1 in types) && (flags and 1 != 0) == idr) { "avc_flag_mismatch" }
        return if (idr) Kind.IDR else Kind.DELTA
    }
    fun validateConfig(config: ByteArray) {
        val (sps, pps) = ProbeMedia.parseConfig(config)
        require(nalTypes(sps) == setOf(7) && nalTypes(pps) == setOf(8))
    }
    fun config(epoch: Long, csd: ByteArray): ByteArray {
        require(epoch > 0); validateConfig(csd)
        return ByteBuffer.allocate(12 + csd.size).putInt(VERSION).putLong(epoch).put(csd).array()
    }
    fun parseConfig(bytes: ByteArray): Pair<Long, ByteArray> {
        require(bytes.size in 18..8208)
        val b = ByteBuffer.wrap(bytes); require(b.int == VERSION)
        val epoch = b.long; require(epoch > 0)
        return epoch to ByteArray(b.remaining()).also { b.get(it); validateConfig(it) }
    }
    fun frame(epoch: Long, id: Long, pts: Long, data: ByteArray, kind: Kind): ByteArray {
        require(epoch > 0 && kind != Kind.CONFIG && id > 0 && pts >= 0 && data.size in 1..SecureLink.MAX_PAYLOAD - HEADER)
        require(kind(data, if (kind == Kind.IDR) 1 else 0) == kind)
        return ByteBuffer.allocate(HEADER + data.size).putInt(VERSION).putInt(kind.ordinal).putLong(epoch).putLong(id).putLong(pts).put(data).array()
    }
    data class Frame(val epoch: Long, val kind: Kind, val frame: ProbeMedia.Frame)
    fun parseFrame(bytes: ByteArray): Frame {
        require(bytes.size in HEADER + 1..SecureLink.MAX_PAYLOAD)
        val b = ByteBuffer.wrap(bytes); require(b.int == VERSION)
        val kind = when (b.int) { 1 -> Kind.IDR; 2 -> Kind.DELTA; else -> error("avc_frame_kind") }
        val epoch = b.long; val id = b.long; val pts = b.long
        require(epoch > 0 && id > 0 && pts >= 0)
        val types = nalTypes(bytes, HEADER)
        require(types.any { it == 1 || it == 5 } && types.none { it in 2..4 })
        require(!(5 in types && 1 in types) && (5 in types) == (kind == Kind.IDR))
        // Retain only the received packet; no second media queue or payload copy.
        return Frame(epoch, kind, ProbeMedia.recoveryFrame(id, pts, bytes, HEADER))
    }
    fun resync(epoch: Long) = ByteBuffer.allocate(12).putInt(VERSION).putLong(epoch.also { require(it > 0) }).array()
    fun parseResync(bytes: ByteArray): Long {
        require(bytes.size == 12); val b = ByteBuffer.wrap(bytes); require(b.int == VERSION)
        return b.long.also { require(it > 0) }
    }
}

/** Two recovery starts per rolling ten-second window; a single 1500ms IDR wait, no retry loop. */
class RecoveryBudget(private val now: () -> Long = System::nanoTime) {
    private val attempts = ArrayDeque<Long>()
    var total = 0L; private set
    fun begin() {
        val ns = now()
        while (attempts.isNotEmpty() && ns - attempts.first >= 10_000_000_000L) attempts.removeFirst()
        check(attempts.size < 2) { "recovery_limit_2_in_10s" }
        attempts.addLast(ns); total++
    }
}

/** Owns no codec or socket. All pending state and accounting are serialized, including in-flight. */
class RecoveringVideoQueue(private val now: () -> Long = System::nanoTime) : Closeable {
    private var onDrop: (Long, Long, String) -> Unit = { _, _, _ -> }
    /** Attach before start; optional numeric observer, no queue/protocol policy changes. */
    @Synchronized fun observeDrops(observer: (Long, Long, String) -> Unit) {
        check(csd == null && encoded == 0L && !closed)
        onDrop = observer
    }
    data class Packet(val type: SecureLink.Type, val bytes: ByteArray, val frame: Long, val epoch: Long, val ns: Long)
    private val queue = ArrayDeque<Packet>()
    private var writing: Packet? = null
    private var csd: ByteArray? = null
    private var bytes = 0
    private var closed = false
    private var epoch = 1L
    private var publishedEpoch = 0L
    private var waitTotal = 0L
    private var waitMax = 0L
    private var terminal = "NONE"
    private var waiting = true
    private var deadline = 0L
    private var syncPending = false
    private var lastSync = Long.MIN_VALUE
    private val budget = RecoveryBudget(now)
    private var dropped = 0L
    private var lastDropped = 0L
    private var reason = "INITIAL_IDR"
    private var encoded = 0L
    private var sent = 0L
    private var writeFailures = 0L
    private var highBytes = 0
    private var nextLog = 0L
    @Synchronized fun copyIfOpen(copy: () -> ByteArray): ByteArray? = if (closed) null else copy()
    @Synchronized fun start(size: ByteArray, config: ByteArray) {
        check(!closed && csd == null); RecoveryVideo.validateConfig(config)
        csd = config.copyOf(); deadline = now() + WAIT_NS; syncPending = true
        add(Packet(SecureLink.Type.START, size, 0, 0, now()))
    }
    private fun retained() = bytes + (csd?.size ?: 0)
    private fun fits(count: Int, size: Int) = queue.size + (if (writing == null) 0 else 1) + count <= 4 && retained().toLong() + size <= SecureLink.MAX_PAYLOAD
    private fun add(packet: Packet) { check(fits(1, packet.bytes.size)); queue.addLast(packet); bytes += packet.bytes.size; highBytes = maxOf(highBytes, retained()) }
    private fun recordDrop(id: Long) {
        dropped++; lastDropped = id
        // Numeric observer only; cannot change queue state or propagate failure.
        runCatching { onDrop(id, dropped, reason) }
    }
    private fun drop(packet: Packet) { bytes -= packet.bytes.size; if (packet.frame > 0) recordDrop(packet.frame) }
    private fun lose(why: String) {
        if (!waiting) {
            try { budget.begin() } catch (e: IllegalStateException) { terminal = "FAILED_RETRY_LIMIT"; throw e }
            // A CONFIG discarded before the writer claims it never created a receiver epoch.
            if (epoch == publishedEpoch) epoch++
            waiting = true; deadline = now() + WAIT_NS; syncPending = true; reason = why
        }
        // START must survive initial admission; all unsent reference dependencies are discarded.
        val iterator = queue.iterator()
        while (iterator.hasNext()) { val packet = iterator.next(); if (packet.type != SecureLink.Type.START) { iterator.remove(); drop(packet) } }
    }
    @Synchronized fun requestSync(failedEpoch: Long) {
        if (closed || failedEpoch < epoch) return
        check(failedEpoch == epoch) { "future_recovery_epoch" }
        if (!waiting) lose("RECEIVER_AGE")
    }
    /** Called only by the encoder owner, never the writer/UI/control reader. */
    @Synchronized fun takeSync(): Boolean {
        if (closed || !syncPending || csd == null) return false
        val ns = now()
        if (lastSync != Long.MIN_VALUE && ns - lastSync < 250_000_000L) return false
        syncPending = false; lastSync = ns; return true
    }
    @Synchronized fun tick() {
        if (!closed && waiting && deadline != 0L && now() >= deadline) {
            terminal = "FAILED_WAIT_TIMEOUT"
            error("idr_wait_1500ms")
        }
    }
    @Synchronized fun offer(id: Long, pts: Long, data: ByteArray, kind: RecoveryVideo.Kind) {
        if (closed) return
        check(csd != null && kind != RecoveryVideo.Kind.CONFIG); encoded++
        tick()
        if (queue.any { it.type != SecureLink.Type.START && now() - it.ns >= AGE_NS }) lose("SENDER_AGE")
        if (!waiting && !fits(1, RecoveryVideo.HEADER + data.size)) lose("SENDER_CAPACITY")
        if (waiting) {
            if (kind != RecoveryVideo.Kind.IDR) { recordDrop(id); return }
            val config = RecoveryVideo.config(epoch, checkNotNull(csd))
            val frame = RecoveryVideo.frame(epoch, id, pts, data, kind)
            if (!fits(2, config.size + frame.size)) { recordDrop(id); return }
            add(Packet(SecureLink.Type.CONFIG, config, 0, epoch, now()))
            add(Packet(SecureLink.Type.FRAME, frame, id, epoch, now()))
            val waited = WAIT_NS - (deadline - now())
            waitTotal += waited; waitMax = maxOf(waitMax, waited)
            waiting = false; syncPending = false
        } else add(Packet(SecureLink.Type.FRAME, RecoveryVideo.frame(epoch, id, pts, data, kind), id, epoch, now()))
    }
    @Synchronized fun poll(): Packet? {
        if (closed) return null
        check(writing == null); tick()
        val first = queue.peekFirst() ?: return null
        if (now() - first.ns >= AGE_NS) {
            check(first.type != SecureLink.Type.START) { "video_start_age_200ms" }
            lose("SENDER_AGE"); return null
        }
        return queue.removeFirst().also {
            writing = it
            if (it.type == SecureLink.Type.CONFIG) {
                check(it.epoch == publishedEpoch + 1)
                publishedEpoch = it.epoch
            }
        }
    }
    @Synchronized fun complete(packet: Packet, success: Boolean = true) {
        if (writing === packet) {
            bytes -= packet.bytes.size; writing = null
            if (success && packet.frame > 0) sent++
            if (!success) { writeFailures++; reason = "MEDIA_WRITE_FAILURE"; terminal = "FAILED_MEDIA_WRITE" }
        }
    }
    @Synchronized fun snapshot(force: Boolean = false): String? {
        val ns = now(); if (!force && ns < nextLog) return null; nextLog = ns + 1_000_000_000L
        return "recovery epoch=$epoch encoderoutput=$encoded written=$sent writeFailures=$writeFailures dropped=$dropped droppedid=$lastDropped reason=$reason attempts=${budget.total} result=${if (terminal != "NONE") terminal else if (waiting) "WAIT_IDR" else "BOUNDARY_QUEUED"} retainedBytes=${retained()} highBytes=$highBytes queue=${queue.size} waitingNs=${if (waiting && deadline != 0L) WAIT_NS - (deadline - ns) else 0} waitTotalNs=$waitTotal waitMaxNs=$waitMax evidence=not_source_or_panel"
    }
    val retainedBytes: Int @Synchronized get() = retained()
    val currentEpoch: Long @Synchronized get() = epoch
    /** Abort a damaged generation: drop the complete unsent reference chain, retain only
     * the already-owned writer until its bounded join/complete. Partial writes are failures. */
    @Synchronized fun abortForRebind() {
        if (closed) return
        reason = "MEDIA_REBIND"
        while (queue.isNotEmpty()) drop(queue.removeFirst())
        close()
    }
    @Synchronized override fun close() { closed = true; queue.clear(); bytes = writing?.bytes?.size ?: 0; csd?.fill(0); csd = null; syncPending = false }
    companion object { const val AGE_NS = 200_000_000L; const val WAIT_NS = 1_500_000_000L }
}

/** Receiver accepts frame jumps only after an authenticated, next-epoch config and a real IDR. */
class RecoveryReceiver(private val now: () -> Long = System::nanoTime) : Closeable {
    private var epoch = 0L
    private var last = 0L
    private var needsIdr = true
    private var invalid = false
    private var closed = false
    private var deadline = 0L
    private var waitTotal = 0L
    private var waitMax = 0L
    private var terminal = "NONE"
    private val budget = RecoveryBudget(now)
    private var dropped = 0L
    private var lastDropped = 0L
    private var accepted = 0L
    private var received = 0L
    private var submitted = 0L
    private var output = 0L
    private var rendered = 0L
    private var nextLog = 0L
    private fun beginRecovery() {
        try { budget.begin() } catch (e: IllegalStateException) { terminal = "FAILED_RETRY_LIMIT"; throw e }
    }
    @Synchronized fun config(bytes: ByteArray): ByteArray {
        check(!closed); tick()
        val (next, config) = RecoveryVideo.parseConfig(bytes)
        check(next == epoch + 1) { "config_epoch_order" }
        if (epoch != 0L && !invalid) beginRecovery()
        epoch = next; needsIdr = true; invalid = false
        // Receiving CONFIG does not restart the input-expiry/previous-IDR wait budget.
        if (deadline == 0L) deadline = now() + RecoveringVideoQueue.WAIT_NS
        return config
    }
    @Synchronized fun frame(frame: RecoveryVideo.Frame): Boolean {
        check(!closed); tick(); received++
        check(frame.epoch <= epoch && epoch > 0) { "frame_before_config" }
        check(frame.frame.id > last) { "frame_replay" }
        if (frame.epoch < epoch || invalid) { dropped++; lastDropped = frame.frame.id; return false }
        if (needsIdr) {
            check(frame.kind == RecoveryVideo.Kind.IDR) { "delta_without_idr" }
            val waited = RecoveringVideoQueue.WAIT_NS - (deadline - now())
            waitTotal += waited; waitMax = maxOf(waitMax, waited)
            needsIdr = false; deadline = 0
        } else check(frame.frame.id == last + 1) { "delta_dependency_gap" }
        last = frame.frame.id; accepted++; return true
    }
    @Synchronized fun invalidate(id: Long): Long {
        check(!closed && epoch > 0)
        if (!invalid) { beginRecovery(); invalid = true; needsIdr = true; deadline = now() + RecoveringVideoQueue.WAIT_NS; dropped++; lastDropped = id }
        return epoch
    }
    @Synchronized fun tick() {
        if (!closed && deadline != 0L && now() >= deadline) {
            terminal = "FAILED_WAIT_TIMEOUT"
            error("receiver_idr_wait_1500ms")
        }
    }
    @Synchronized fun submitted() { if (!closed) submitted++ }
    @Synchronized fun output() { if (!closed) output++ }
    @Synchronized fun rendered() { if (!closed) rendered++ }
    @Synchronized fun snapshot(force: Boolean = false): String? {
        val ns = now(); if (!force && ns < nextLog) return null; nextLog = ns + 1_000_000_000L
        return "recovery epoch=$epoch received=$received dependencyaccepted=$accepted codecinput=$submitted codecrelease=$output codeccallback=$rendered dropped=$dropped droppedid=$lastDropped reason=${if (invalid) "INPUT_AGE" else "EPOCH_BOUNDARY"} attempts=${budget.total} result=${if (terminal != "NONE") terminal else if (needsIdr) "WAIT_IDR" else "DEPENDENCY_VALID"} waitTotalNs=$waitTotal waitMaxNs=$waitMax waitingNs=${if (deadline != 0L) RecoveringVideoQueue.WAIT_NS - (deadline - ns) else 0} evidence=not_panel"
    }
    @Synchronized override fun close() { closed = true; invalid = true; deadline = 0 }
}
