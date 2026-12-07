package dev.tvlink.protocol

import java.nio.ByteBuffer

object ProbeMedia {
    const val WIDTH = 1920
    const val HEIGHT = 1080
    const val FPS = 60

    data class Size(val width: Int, val height: Int) {
        fun encode() = ByteBuffer.allocate(8).putInt(width).putInt(height).array()
        fun isProbeSize() = width == WIDTH && height == HEIGHT
    }

    fun parseSize(data: ByteArray): Size {
        require(data.size == 8)
        val b = ByteBuffer.wrap(data)
        return Size(b.int, b.int).also { require(it.isProbeSize()) }
    }

    fun config(first: ByteArray, second: ByteArray): ByteArray {
        require(first.size in 1..4096 && second.size in 1..4096)
        return ByteBuffer.allocate(4 + first.size + second.size).putInt(first.size).put(first).put(second).array()
    }

    fun parseConfig(value: ByteArray): Pair<ByteArray, ByteArray> {
        require(value.size in 6..8196)
        val b = ByteBuffer.wrap(value)
        val size = b.int
        require(size in 1..4096 && b.remaining() - size in 1..4096)
        return ByteArray(size).also { b.get(it) } to ByteArray(b.remaining()).also { b.get(it) }
    }

    private const val FRAME_HEADER = 16

    class Frame internal constructor(val id: Long, val ptsUs: Long, private val packet: ByteArray, private val offset: Int = FRAME_HEADER) {
        val size: Int get() = packet.size - offset

        fun copyTo(buffer: ByteBuffer) {
            buffer.put(packet, offset, size)
        }
    }

    internal fun recoveryFrame(id: Long, ptsUs: Long, packet: ByteArray, offset: Int) = Frame(id, ptsUs, packet, offset)

    fun frame(id: Long, ptsUs: Long, data: ByteBuffer): ByteArray {
        require(id > 0 && ptsUs >= 0 && data.remaining() in 1..SecureLink.MAX_PAYLOAD - FRAME_HEADER)
        return ByteBuffer.allocate(FRAME_HEADER + data.remaining()).putLong(id).putLong(ptsUs).put(data).array()
    }

    /** Takes the freshly decoded packet; callers must not mutate or reuse it after handoff. */
    fun parseFrame(data: ByteArray): Frame {
        require(data.size in FRAME_HEADER + 1..SecureLink.MAX_PAYLOAD)
        val b = ByteBuffer.wrap(data)
        val id = b.long
        val pts = b.long
        require(id > 0 && pts >= 0)
        return Frame(id, pts, data)
    }
}
