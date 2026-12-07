package dev.tvlink.protocol

import java.io.Closeable
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Only transfer this fresh capability through the authenticated parent control channel, in memory.
 * One fresh material per session/request/generation. No Android or negotiation is wired here. */
class UdpAudioKeyMaterial private constructor(internal val capability: ByteArray, internal val salt: ByteArray) : Closeable {
    private var closed = false
    private var boundContext: ByteArray? = null
    private var owners = 0
    // A capability is bound once and each role/direction owns exactly one nonce/replay state.
    // Reconstructing a sender with the same material must never restart nonce zero.
    @Synchronized internal fun claim(context: ByteArray, direction: UdpAudioDirection, role: UdpAudioRole) {
        check(!closed)
        val binding = context.copyOf(32)
        val existing = boundContext
        if (existing == null) boundContext = binding else {
            val matches = existing.contentEquals(binding)
            binding.fill(0)
            check(matches) { "Fresh UDP material required for a new binding" }
        }
        val bit = 1 shl (direction.ordinal * 2 + role.ordinal)
        check(owners and bit == 0) { "UDP direction/role already owned; fresh material required" }
        owners = owners or bit
    }
    @Synchronized internal fun derive(context: ByteArray): ByteArray {
        check(!closed)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val extracted = mac.doFinal(capability)
        return try {
            mac.init(SecretKeySpec(extracted, "HmacSHA256"))
            mac.doFinal(context)
        } finally { extracted.fill(0) }
    }
    @Synchronized internal fun codecKeys(context: ByteArray, direction: UdpAudioDirection,
                                        role: UdpAudioRole): Pair<ByteArray, ByteArray> {
        claim(context, direction, role)
        val key = derive("tvLink/audio-udp/key/v1".toByteArray(Charsets.US_ASCII) + context)
        return try {
            val prefix = derive("tvLink/audio-udp/nonce/v1".toByteArray(Charsets.US_ASCII) + context)
            try { key to prefix.copyOf(4) } finally { prefix.fill(0) }
        } catch (failure: Exception) { key.fill(0); throw failure }
    }
    @Synchronized override fun close() {
        capability.fill(0); salt.fill(0); boundContext?.fill(0); owners = 0; closed = true
    }
    @Synchronized internal fun exportAuthenticated(): ByteArray { check(!closed); return capability + salt }
    override fun toString() = "UdpAudioKeyMaterial(redacted)"
    companion object {
        internal fun importAuthenticated(bytes: ByteArray): UdpAudioKeyMaterial = try {
            require(bytes.size == 64)
            UdpAudioKeyMaterial(bytes.copyOfRange(0, 32), bytes.copyOfRange(32, 64))
        } finally { bytes.fill(0) }
        fun fresh(): UdpAudioKeyMaterial = UdpAudioKeyMaterial(
            ByteArray(32).also { SecureRandom().nextBytes(it) },
            ByteArray(32).also { SecureRandom().nextBytes(it) })
    }
}

class UdpAudioBinding(parentSession: ByteArray, val request: Long, val generation: Long) {
    internal val parent = parentSession.copyOf()
    init { require(parent.size == 16 && request > 0 && generation > 0) }
}

enum class UdpAudioDirection { PHONE_TO_TV, TV_TO_PHONE }
enum class UdpAudioRole { SENDER, RECEIVER }

/** Fixed 68-byte AAD, 960-byte PCM fragment, 16-byte GCM tag = 1044 bytes, no IP fragmentation.
 * Each instance is a single direction and owns its monotonic nonce and 64-packet receive window.
 * Separate sender/receiver instances must be created from the same fresh material and binding. */
class UdpAudioCodec(material: UdpAudioKeyMaterial, binding: UdpAudioBinding,
                    private val direction: UdpAudioDirection, private val role: UdpAudioRole) : Closeable {
    private val parent = binding.parent.copyOf()
    private val request = binding.request
    internal val generation = binding.generation
    private val key: ByteArray
    private val nonceSalt: ByteArray
    private var nextNonce = 0L
    private var highestNonce = -1L
    private var replayBits = 0L
    private var closed = false
    init {
        val context = ByteBuffer.allocate(16 + 8 + 8 + 1).put(parent).putLong(request)
            .putLong(generation).put(direction.ordinal.toByte()).array()
        val derived = material.codecKeys(context, direction, role)
        key = derived.first
        nonceSalt = derived.second
    }
    @Synchronized fun packetize(sequence: Long, sourceReceiptNs: Long, pcm: ByteArray): List<ByteArray> {
        check(!closed && role == UdpAudioRole.SENDER)
        require(sequence >= 0 && sourceReceiptNs >= 0 && pcm.size == AudioPcm.FRAME_BYTES)
        // Reserve both nonces before emitting anything. Exhaustion permanently fails this codec.
        if (nextNonce > Long.MAX_VALUE - 2) { close(); error("UDP nonce exhausted") }
        val first = nextNonce
        nextNonce += 2
        return (0..1).map { index ->
            val nonce = first + index
            val header = ByteBuffer.allocate(HEADER_BYTES).putInt(MAGIC).put(1.toByte())
                .put(direction.ordinal.toByte()).putShort(HEADER_BYTES.toShort()).put(parent)
                .putLong(request).putLong(generation).putLong(sequence).putLong(sourceReceiptNs)
                .putLong(nonce).put(index.toByte()).put(2.toByte()).putShort(FRAGMENT_BYTES.toShort()).array()
            val cipher = cipher(Cipher.ENCRYPT_MODE, nonce)
            cipher.updateAAD(header)
            header + cipher.doFinal(pcm, index * FRAGMENT_BYTES, FRAGMENT_BYTES)
        }
    }
    internal class Fragment(val sequence: Long, val receipt: Long, val index: Int, val pcm: ByteArray)
    @Synchronized internal fun authenticate(packet: ByteArray): Fragment? {
        if (closed || role != UdpAudioRole.RECEIVER || packet.size != PACKET_BYTES) return null
        val b = ByteBuffer.wrap(packet)
        if (b.int != MAGIC || b.get().toInt() != 1 || b.get().toInt() != direction.ordinal ||
            b.short.toInt() != HEADER_BYTES) return null
        val claimedParent = ByteArray(16).also { b.get(it) }
        if (!claimedParent.contentEquals(parent) || b.long != request || b.long != generation) return null
        val seq = b.long; val receipt = b.long; val nonce = b.long
        val index = b.get().toInt(); val count = b.get().toInt(); val length = b.short.toInt()
        if (seq < 0 || receipt < 0 || nonce < 0 || index !in 0..1 || count != 2 || length != FRAGMENT_BYTES) return null
        if (highestNonce >= nonce) {
            val behind = highestNonce - nonce
            if (behind >= REPLAY_WINDOW || (replayBits and (1L shl behind.toInt())) != 0L) return null
        }
        val clear = try {
            val cipher = cipher(Cipher.DECRYPT_MODE, nonce)
            cipher.updateAAD(packet, 0, HEADER_BYTES)
            cipher.doFinal(packet, HEADER_BYTES, FRAGMENT_BYTES + 16)
        } catch (_: GeneralSecurityException) { return null }
        // Authentication must succeed before a high nonce can move the window.
        if (nonce > highestNonce) {
            val jump = nonce - highestNonce
            replayBits = if (highestNonce < 0 || jump >= REPLAY_WINDOW) 1L else (replayBits shl jump.toInt()) or 1L
            highestNonce = nonce
        } else replayBits = replayBits or (1L shl (highestNonce - nonce).toInt())
        return Fragment(seq, receipt, index, clear)
    }
    private fun cipher(mode: Int, nonce: Long): Cipher = Cipher.getInstance("AES/GCM/NoPadding").also {
        val iv = ByteBuffer.allocate(12).put(nonceSalt).putLong(nonce).array()
        it.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
    }
    @Synchronized override fun close() {
        closed = true; key.fill(0); nonceSalt.fill(0); replayBits = 0; highestNonce = -1
    }
    override fun toString() = "UdpAudioCodec(redacted)"
    companion object {
        const val HEADER_BYTES = 68
        const val FRAGMENT_BYTES = 960
        const val PACKET_BYTES = HEADER_BYTES + FRAGMENT_BYTES + 16
        const val MAX_DATAGRAM_BYTES = 1200
        const val REPLAY_WINDOW = 64L
        private const val MAGIC = 0x54554131
    }
}

/** Single owner, nonblocking reassembly. A newer complete chunk advances the sequence floor
 * immediately; missing old chunks are dropped, never awaited. Call expire on idle socket ticks.
 * Only authenticated fragments allocate slots. PCM is erased on all discard/close paths. */
class UdpAudioReassembler(private val codec: UdpAudioCodec, private val generation: Long) : Closeable {
    private class Slot(val sequence: Long, val receipt: Long, val started: Long) {
        val parts = arrayOfNulls<ByteArray>(2)
        fun erase() { parts.forEach { it?.fill(0) } }
    }
    private val slots = sortedMapOf<Long, Slot>()
    private var floor = -1L
    private var closed = false
    private var lastTime: Long? = null
    var droppedChunks = 0L; private set
    var rejectedPackets = 0L; private set
    val pendingChunks: Int @Synchronized get() = slots.size
    init { require(generation > 0 && generation == codec.generation) }
    @Synchronized fun receive(packet: ByteArray, nowNs: Long): AudioPcm.Chunk? {
        if (closed) return null
        expire(nowNs)
        val fragment = codec.authenticate(packet) ?: run { rejectedPackets++; return null }
        try {
            if (fragment.sequence <= floor) { rejectedPackets++; return null }
            var slot = slots[fragment.sequence]
            if (slot == null) {
                if (slots.size == 4) {
                    val oldest = slots.firstKey()
                    if (fragment.sequence < oldest) { rejectedPackets++; return null }
                    retireThrough(oldest)
                }
                slot = Slot(fragment.sequence, fragment.receipt, nowNs)
                slots[fragment.sequence] = slot
            }
            if (slot.receipt != fragment.receipt || slot.parts[fragment.index] != null) {
                rejectedPackets++; return null
            }
            slot.parts[fragment.index] = fragment.pcm.copyOf()
            if (slot.parts.any { it == null }) return null
            val pcm = slot.parts[0]!! + slot.parts[1]!!
            slots.remove(fragment.sequence)
            slot.erase()
            retireThrough(fragment.sequence)
            return AudioPcm.Chunk(generation, fragment.sequence, fragment.receipt, pcm)
        } finally { fragment.pcm.fill(0) }
    }
    @Synchronized fun expire(nowNs: Long) {
        if (closed) return
        lastTime?.let { require(nowNs - it >= 0) { "Local monotonic clock moved backwards" } }
        lastTime = nowNs
        val expired = slots.values.filter { nowNs - it.started >= AudioPcm.MAX_AGE_NS }.map { it.sequence }
        if (expired.isNotEmpty()) retireThrough(expired.maxOrNull()!!)
    }
    private fun retireThrough(sequence: Long) {
        floor = maxOf(floor, sequence)
        val old = slots.keys.takeWhile { it <= floor }
        old.forEach { slots.remove(it)!!.erase(); droppedChunks++ }
    }
    @Synchronized override fun close() {
        closed = true; slots.values.forEach { it.erase() }; slots.clear(); codec.close()
    }
}
