package dev.tvlink.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Linux TCP_INFO UAPI. Offsets do not depend on pointer size. Read only the returned prefix. */
object TcpInfo {
    enum class Field(val offset: Int, val width: Int, val counter: Boolean = false) {
        STATE(0, 1), RETRANSMITS(2, 1), PROBES(3, 1), BACKOFF(4, 1),
        RTO_US(8, 4), SND_MSS(16, 4), RCV_MSS(20, 4), UNACKED(24, 4), SACKED(28, 4), LOST(32, 4),
        RETRANS(36, 4), RTT_US(68, 4), RTTVAR_US(72, 4), SND_SSTHRESH(76, 4),
        SND_CWND(80, 4), RCV_SPACE(96, 4), TOTAL_RETRANS(100, 4, true),
        BYTES_ACKED(120, 8, true), BYTES_RECEIVED(128, 8, true), NOTSENT_BYTES(144, 4),
        RWND_LIMITED_US(176, 8, true), SNDBUF_LIMITED_US(184, 8, true),
        BYTES_RETRANS(208, 8, true), RCV_OOOPACK(224, 4, true), SND_WND(228, 4),
    }

    fun parse(bytes: ByteArray, length: Int, order: ByteOrder): Map<Field, ULong> {
        require(length in 0..bytes.size)
        val data = ByteBuffer.wrap(bytes).order(order)
        return buildMap {
            for (field in Field.entries) if (field.offset + field.width <= length) {
                put(field, when (field.width) {
                    1 -> data.get(field.offset).toUByte().toULong()
                    4 -> data.getInt(field.offset).toUInt().toULong()
                    8 -> data.getLong(field.offset).toULong()
                    else -> error("Invalid TCP_INFO field width")
                })
            }
        }
    }

    /** No delta on first/missing sample, reset, or a different socket. Unchanged counters yield zero. */
    fun delta(field: Field, before: ULong?, after: ULong?, sameSocket: Boolean): ULong? =
        if (field.counter && sameSocket && before != null && after != null && after >= before) after - before else null

    enum class QueueField { SEND_Q, RECV_Q, OUTQ_NSD, SNDBUF }

    data class Reading(val optlen: Int, val fields: Map<Field, ULong>, val queues: Map<QueueField, Int>) {
        fun usable(sender: Boolean): Boolean = fields[Field.STATE] == 1uL &&
            fields.keys.containsAll(listOf(Field.RTT_US, Field.RTO_US, Field.TOTAL_RETRANS, Field.SND_CWND)) &&
            if (sender) queues.getOrDefault(QueueField.SEND_Q, -1) >= 0 &&
                (Field.NOTSENT_BYTES in fields || queues.getOrDefault(QueueField.OUTQ_NSD, -1) >= 0) &&
                Field.SND_WND in fields
            else queues.getOrDefault(QueueField.RECV_Q, -1) >= 0

        fun json() = buildString {
            append("\"optlen\":$optlen")
            for ((key, value) in fields) append(",\"${key.name.lowercase()}\":$value")
            for ((key, value) in queues) append(",\"${key.name.lowercase()}\":$value")
        }
    }
}

data class TcpSample(val request: Long, val startNs: Long, val endNs: Long, val api: Int, val reading: TcpInfo.Reading) {
    internal fun json(seq: Long, capability: Boolean) =
        "{\"schema\":1,\"phase\":\"${if (capability) "TCP_CAPABILITY" else "TCP"}\",\"seq\":$seq," +
            "\"request\":$request,\"clock_ns\":$startNs,\"end_ns\":$endNs,\"api\":$api,${reading.json()}}\n"

    fun capabilityJson() = json(1, true)
    fun edgeJson() = json(1, false) // A single media TCP row in its own file, not part of the periodic sequence.
}

/** A sampling window belongs to one live request; no catch-up burst or emission at the boundary. */
class TcpSampleWindow private constructor(val startNs: Long, val spanNs: Long, visible: Boolean) {
    constructor(startNs: Long, spanNs: Long = SPAN_NS) : this(startNs, spanNs, false)

    init {
        require(if (visible) spanNs in 1..PublicClock.BUDGET_MS * 1_000_000L
                else spanNs == HdmiCapture.Profile.LINK.spanNs || spanNs in SPAN_NS..90_000_000_000L)
    }
    private var latest: Long? = null
    private var stopped = false

    fun contains(nowNs: Long): Boolean = nowNs - startNs in 0 until spanNs

    @Synchronized fun admit(nowNs: Long): Boolean {
        if (stopped || !contains(nowNs) || latest?.let { nowNs - it < PERIOD_NS } == true) return false
        latest = nowNs
        return true
    }

    @Synchronized fun stop() { stopped = true }

    companion object {
        const val PERIOD_NS = 100_000_000L
        const val SPAN_NS = 45_000_000_000L

        fun forVisible(startNs: Long, spanNs: Long) = TcpSampleWindow(startNs, spanNs, true)
    }
}
