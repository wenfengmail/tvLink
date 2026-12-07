package dev.tvlink.receiver

import dev.tvlink.protocol.ProbeMedia
import java.io.DataInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.security.DigestInputStream
import java.nio.ByteBuffer

/** Streaming, bounded parser. All original bytes are hashed before the codec exists. */
internal class LocalReplayFixture(input: InputStream,
    private val codecPtsMapping: ((request: Long, id: Long, originalPtsUs: Long) -> Long)? = null
) : AutoCloseable {
    private val source = DataInputStream(input)
    val count: Int
    val request: Long
    val firstPtsUs: Long
    val csd: List<ByteArray>
    private var index = 0
    private var previousId = 0L
    private var previousPts = -1L
    data class Au(val frame: ProbeMedia.Frame, val flags: Int, val relativeDueNs: Long, val originalPtsUs: Long)
    init {
        require(source.readLong() == 0x54564c5230303031L)
        require(source.readInt() == 1)
        count = source.readInt().also { require(it in 1..8192) }
        request = source.readLong().also { require(it > 0) }
        firstPtsUs = source.readLong().also { require(it >= 0) }
        csd = listOf(7, 8).map { kind ->
            ByteArray(source.readInt().also { require(it in 1..4096) }).also {
                source.readFully(it); require(nalTypes(it, 0) == setOf(kind))
            }
        }
    }
    fun next(): Au? {
        check(!Thread.currentThread().isInterrupted)
        if (index == count) { require(source.read() == -1); return null }
        val id = source.readLong()
        val pts = source.readLong()
        val flags = source.readInt()
        val due = source.readLong()
        val length = source.readInt().also { require(it in 1..(2 * 1024 * 1024 - 40)) }
        require(id > previousId && pts > previousPts && pts >= firstPtsUs)
        require(flags == 0 || flags == 1)
        require(due == Math.multiplyExact(Math.subtractExact(pts, firstPtsUs), 1000L) && due < 60_000_000_000L)
        // Exactly one owned AU packet. No full-file array and no payload rewriting.
        val packet = ByteArray(16 + length)
        ByteBuffer.wrap(packet).putLong(id).putLong(pts)
        source.readFully(packet, 16, length)
        val types = nalTypes(packet, 16)
        require(types.any { it == 1 || it == 5 } && types.none { it in 2..4 } && !(1 in types && 5 in types))
        require((5 in types) == (flags == 1))
        if (index == 0) require(flags == 1 && pts == firstPtsUs && due == 0L)
        // Only the diagnostic packet header changes, after original eligibility validation.
        // The sole owned packet and encoded payload remain intact; default is byte-identical.
        codecPtsMapping?.let { mapping ->
            val mapped = mapping(request, id, pts).also { require(it >= 0) }
            ByteBuffer.wrap(packet).putLong(8, mapped)
        }
        previousId = id; previousPts = pts; index++
        return Au(ProbeMedia.parseFrame(packet), flags, due, pts)
    }
    override fun close() = source.close()
    companion object {
        const val ASSET = "tv-local-replay.v1.bin"
        const val HASH = "d987a73f3015f41b7a2a67fbf7103b8d4edf4ee5b6066f26d3f8bc5d2adba598"
        const val BYTES = 28198740L
        fun validate(open: () -> InputStream, expectedHash: String = HASH, expectedBytes: Long = BYTES): Int {
            require(expectedBytes in 1..96L * 1024 * 1024)
            val hash = MessageDigest.getInstance("SHA-256")
            var readBytes = 0L
            val bounded = object : java.io.FilterInputStream(open()) {
                override fun read(): Int = super.read().also { if (it >= 0) { readBytes++; require(readBytes <= expectedBytes) } }
                override fun read(b: ByteArray, off: Int, len: Int): Int = `in`.read(b, off, len).also {
                    if (it > 0) { readBytes += it; require(readBytes <= expectedBytes) }
                }
            }
            var count = 0
            DigestInputStream(bounded, hash).use { stream ->
                LocalReplayFixture(stream).use { fixture ->
                    while (fixture.next() != null) count++
                }
            }
            require(readBytes == expectedBytes)
            require(hash.digest().joinToString("") { "%02x".format(it) } == expectedHash)
            return count
        }
        /** Validate Annex B or 4-byte lengths without allocating or altering payload slices. */
        private fun nalTypes(bytes: ByteArray, offset: Int): Set<Int> {
            fun prefix(i: Int): Int = when {
                i + 3 <= bytes.size && bytes[i] == 0.toByte() && bytes[i+1] == 0.toByte() && bytes[i+2] == 1.toByte() -> 3
                i + 4 <= bytes.size && bytes[i] == 0.toByte() && bytes[i+1] == 0.toByte() && bytes[i+2] == 0.toByte() && bytes[i+3] == 1.toByte() -> 4
                else -> 0
            }
            val types = mutableSetOf<Int>()
            fun header(i: Int) {
                require(i < bytes.size)
                val b = bytes[i].toInt() and 255
                require(b and 128 == 0 && b and 31 in 1..23); types.add(b and 31)
            }
            var pos = offset
            if (prefix(pos) != 0) {
                while (pos < bytes.size) {
                    val p = prefix(pos)
                    if (p != 0) { header(pos+p); pos += p+1 } else pos++
                }
            } else {
                while (pos < bytes.size) {
                    require(pos + 4 < bytes.size)
                    val length = ByteBuffer.wrap(bytes, pos, 4).int
                    pos += 4; require(length > 0 && length <= bytes.size-pos); header(pos); pos += length
                }
            }
            require(types.isNotEmpty()); return types
        }
    }
}
