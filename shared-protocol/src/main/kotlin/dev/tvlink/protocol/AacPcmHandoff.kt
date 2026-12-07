package dev.tvlink.protocol

import java.io.Closeable

/** Fixed three slots shared by codec pending output, queued PCM and the writer's inflight lease.
 * Only copied PCM crosses owners. Close revokes writes, but the writer zeroes its own lease. */
class AacPcmHandoff(private val clock: () -> Long = System::nanoTime) : Closeable {
    internal class Slot {
        internal val bytes = ByteArray(AacFormat.PCM_BYTES * 2)
        var pts = -1L; internal set
        var receipt = -1L; internal set
        var size = 0; internal set
        internal var state = 0 // free, pending, ready, inflight
        internal var order = 0L
        internal var epoch = 0L
    }
    class Lease internal constructor(internal val slot: Slot, internal val epoch: Long) {
        internal val owner = Thread.currentThread()
        val pts = slot.pts
        val receipt = slot.receipt
        val size = slot.size
    }
    private val slots = Array(AacFormat.QUEUE_SLOTS) { Slot() }
    private var serial = 0L
    private var closed = false
    private val writeGate = Any()
    @Synchronized fun reserve(pts: Long, receipt: Long): Boolean {
        if (closed) return false
        require(pts >= 0 && receipt >= 0 && slots.none { it.state != 0 && it.pts == pts })
        val slot = slots.firstOrNull { it.state == 0 } ?: return false
        slot.pts = pts; slot.receipt = receipt; slot.state = 1
        return true
    }
    @Synchronized fun abandon(pts: Long) {
        slots.firstOrNull { it.state == 1 && it.pts == pts }?.let { clear(it) }
    }
    @Synchronized fun transfer(pts: Long, pcm: ByteArray): Boolean {
        if (closed) return false
        val slot = checkNotNull(slots.firstOrNull { it.state == 1 && it.pts == pts })
        require(pcm.size <= slot.bytes.size && pcm.size % 4 == 0)
        if (!AacOutputService.fresh(slot.receipt, clock())) { clear(slot); return false }
        pcm.copyInto(slot.bytes); slot.size = pcm.size; slot.order = serial++; slot.state = 2
        return true
    }
    @Synchronized fun claim(): Lease? {
        if (closed) return null
        check(slots.none { it.state == 3 })
        var next: Slot? = null
        for (slot in slots) if (slot.state == 2 && (next == null || slot.order < next.order)) next = slot
        val slot = next ?: return null
        slot.state = 3; slot.epoch++; return Lease(slot, slot.epoch)
    }
    /** Admission is serialized with revocation; only the writer can use an inflight slot.
     * An admitted call keeps its bytes until release. No Track call holds the codec metadata lock. */
    fun write(lease: Lease, offset: Int, current: () -> Boolean,
        sink: (ByteArray, Int, Int) -> Int): Int? {
        return synchronized(writeGate) {
            val slot = lease.slot
            val writable = synchronized(this) {
                check(Thread.currentThread() === lease.owner && slots.any { it === slot } && slot.state == 3 && slot.epoch == lease.epoch)
                require(offset in 0..lease.size)
                !closed && current() && AacOutputService.fresh(lease.receipt, clock())
            }
            // Codec metadata and copies never wait for the actual Track call.
            if (writable) sink(slot.bytes, offset, lease.size - offset) else null
        }
    }
    @Synchronized fun release(lease: Lease) {
        val slot = lease.slot
        check(Thread.currentThread() === lease.owner && slots.any { it === slot } && slot.state == 3 && slot.epoch == lease.epoch); clear(slot)
    }
    @Synchronized fun occupied(): Int = slots.count { it.state != 0 }
    @Synchronized override fun close() {
        // Revoke new admissions immediately. Never wait here for a Track call: its owner's ACK
        // and join consume the original total shutdown budget, including any inflight call.
        closed = true
        for (slot in slots) if (slot.state != 3) clear(slot)
    }
    private fun clear(slot: Slot) {
        slot.bytes.fill(0); slot.pts = -1; slot.receipt = -1; slot.size = 0; slot.state = 0
    }
}

/** Receiver + codec + track must each exit; resource release failure stays sticky. */
class AacSplitOwnerAcks {
    private val results = arrayOfNulls<Boolean>(3)
    @Synchronized fun finish(owner: Int, released: Boolean): Boolean {
        require(owner in results.indices); check(results[owner] == null)
        results[owner] = released
        return results.all { it != null }
    }
    @Synchronized fun clean(): Boolean = results.all { it == true }
    /** Register all owners before launch. A start failure never invents an exit for launched owners. */
    fun launch(start: (Int) -> Unit, cancel: () -> Unit, unstarted: (Int) -> Unit) {
        var launched = 0
        try {
            for (owner in results.indices) { start(owner); launched++ }
        } catch (e: Throwable) {
            try { cancel() } finally { for (owner in launched until results.size) unstarted(owner) }
            throw e
        }
    }
}
