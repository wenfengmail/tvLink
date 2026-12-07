package dev.tvlink.protocol

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.locks.LockSupport

/** Public deterministic bytes only. No media or arbitrary payload input. */
object DiagnosticLoad {
    const val PHONE_IP = "192.168.31.30"
    const val TV_IP = "192.168.31.232"
    const val PORT = SecureLink.PORT
    const val HZ = 60
    const val SECONDS = 30
    const val RECORDS = HZ * SECONDS
    const val BUDGET_BYTES = 30_000_000L
    const val NS = 1_000_000_000L
    private const val BASE = 16_666

    fun size(slot: Int): Int {
        require(slot in 1..RECORDS)
        return BASE + if (slot % 3 == 1) 0 else 1
    }

    private fun template(size: Int) = ByteArray(size) { i -> ((i * 29 xor (i ushr 3)) and 255).toByte() }
    private val templates = arrayOf(template(BASE), template(BASE + 1))
    private val hashes = templates.map { bytes -> MessageDigest.getInstance("SHA-256").run {
        update(bytes, Int.SIZE_BYTES, bytes.size - Int.SIZE_BYTES)
        digest()
    } }

    fun publicRecord(slot: Int): ByteArray = templates[size(slot) - BASE].copyOf().also { ByteBuffer.wrap(it).putInt(slot) }

    class Verifier(private val link: Any, private val request: Long) {
        private val digest = MessageDigest.getInstance("SHA-256")
        var count = 0; private set
        var bytes = 0L; private set
        var lastSlot = 0; private set
        private var stopped = false

        fun receive(owner: Any, id: Long, payload: ByteArray): Boolean {
            if (stopped || owner !== link || id != request || payload.size !in BASE..(BASE + 1)) return false
            val slot = ByteBuffer.wrap(payload).int
            if (slot <= lastSlot || slot > RECORDS || payload.size != size(slot) || bytes + payload.size > BUDGET_BYTES) return false
            digest.update(payload, Int.SIZE_BYTES, payload.size - Int.SIZE_BYTES)
            if (!MessageDigest.isEqual(hashes[payload.size - BASE], digest.digest())) return false
            lastSlot = slot; count++; bytes += payload.size
            return true
        }

        fun stop() { stopped = true }
    }

    /** Never catch up with a burst after a stall. Missed slots are visible as gaps. */
    class Pacer(private val start: Long, private val seconds: Int = SECONDS) {
        init { require(seconds in 1..SECONDS) }
        private var previous = 0
        private var lastStart = start - NS
        val durationNs = seconds * NS
        @Volatile private var stopped = false

        fun stop() { stopped = true }

        fun next(now: () -> Long = System::nanoTime, wait: (Long) -> Unit = { LockSupport.parkNanos(it) }): Int? {
            while (!stopped && !Thread.currentThread().isInterrupted) {
                val current = now()
                val elapsed = current - start
                if (elapsed >= durationNs || previous >= seconds * HZ) return null
                val slot = maxOf(previous + 1, ((elapsed.coerceAtLeast(0) * HZ + HZ - 1) / NS).toInt() + 1)
                val scheduled = start + (slot - 1) * NS / HZ
                val earliest = maxOf(scheduled, lastStart + NS / HZ - 1_000_000)
                if (current >= earliest) {
                    previous = slot
                    lastStart = current
                    return slot
                }
                wait(earliest - current)
            }
            return null
        }
    }

    /** Same record cipher and sizes, no socket or codec; public ephemeral key, never persisted. */
    fun micro(evidence: ProbeEvidence) {
        val key = ByteArray(16).also(java.security.SecureRandom()::nextBytes)
        val seal = RecordCipher(key); val open = RecordCipher(key)
        key.fill(0)
        val verify = Verifier(this, 1)
        val start = System.nanoTime()
        val pace = Pacer(start, 3)
        var recordNs = -1L
        var ok = false
        try {
            while (true) {
                val slot = pace.next() ?: break
                val t0 = System.nanoTime()
                val payload = publicRecord(slot)
                val clear = ByteBuffer.allocate(9 + payload.size).put(SecureLink.Type.DIAGNOSTIC.ordinal.toByte()).putLong(1).put(payload).array()
                val t1 = System.nanoTime()
                val encrypted = seal.encrypt(clear)
                val t2 = System.nanoTime()
                val decrypted = open.decrypt(encrypted)
                val t3 = System.nanoTime()
                val copied = decrypted.copyOfRange(9, decrypted.size)
                val t4 = System.nanoTime()
                check(verify.receive(this, 1, copied))
                val t5 = System.nanoTime()
                evidence.record(ProbeEvidence.Metric(ProbeEvidence.Phase.MICRO, slot.toLong(), payload.size.toLong(),
                    durationNs = t5 - t0, packNs = t1 - t0, cryptoNs = t3 - t2, waitNs = t2 - t1,
                    copyNs = t4 - t3, checkNs = t5 - t4, recordNs = recordNs))
                recordNs = System.nanoTime() - t5
            }
            ok = verify.count == 3 * HZ
        } finally {
            evidence.record(ProbeEvidence.Metric(ProbeEvidence.Phase.MICRO_SUMMARY, verify.count.toLong(), verify.bytes,
                durationNs = System.nanoTime() - start, outcome = if (ok) ProbeEvidence.Outcome.OK else ProbeEvidence.Outcome.INCOMPLETE))
            evidence.finish()
        }
    }
}
