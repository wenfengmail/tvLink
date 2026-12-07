package dev.tvlink.receiver

import dev.tvlink.protocol.SecureLink

/** Reader-thread trace: no formatting or allocation per frame. Durations are TV-local. */
internal class ReceiverTrace(private val emit: (Long, String) -> Unit) {
    private val rows = Array(24) { LongArray(13) }
    private var next = 0
    private var count = 0
    private var request = 0L
    private var frame = 0L
    private var pts = 0L
    private var bytes = 0
    private var start = 0L
    var inputNs = -1L
    var copyNs = -1L
    var queueNs = -1L

    fun begin(id: Long, frameId: Long, ptsUs: Long, size: Int) {
        request = id; frame = frameId; pts = ptsUs; bytes = size
        start = System.nanoTime()
        inputNs = -1; copyNs = -1; queueNs = -1
    }

    fun finish(wire: SecureLink.ReadTiming, outcome: String) {
        val row = rows[next]
        row[0] = request; row[1] = frame; row[2] = pts; row[3] = bytes.toLong()
        row[4] = wire.startNs; row[5] = wire.availableBytes.toLong()
        row[6] = wire.readNs; row[7] = wire.decryptNs; row[8] = start
        row[9] = inputNs; row[10] = copyNs; row[11] = queueNs
        row[12] = System.nanoTime() - start
        next = (next + 1) % rows.size
        count = minOf(count + 1, rows.size)
        if (frame == 1L || frame % 60 == 0L || outcome != "ok" ||
            maxOf(row[7], row[12]) >= 25_000_000) log(row, outcome)
    }

    fun tail(reason: String) {
        for (i in 0 until count) log(rows[(next - count + i + rows.size) % rows.size], reason)
        count = 0
    }

    private fun log(r: LongArray, outcome: String) {
        emit(r[0], "rx_segment frame=${r[1]} ptsUs=${r[2]} bytes=${r[3]} readStartNs=${r[4]} availableBytes=${r[5]} " +
            "readNs=${r[6]} decryptNs=${r[7]} decodeStartNs=${r[8]} inputNs=${r[9]} copyNs=${r[10]} queueNs=${r[11]} " +
            "decodeNs=${r[12]} sample=$outcome")
    }
}
