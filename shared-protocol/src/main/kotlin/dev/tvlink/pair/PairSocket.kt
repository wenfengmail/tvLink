package dev.tvlink.pair

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Socket

/** Bridges PairEnrollment.IO to a real TCP socket with u8/u32 framing. */
class PairSocket(private val socket: Socket, totalBudgetMs: Long = 60_000) : PairEnrollment.IO, AutoCloseable {
    init { require(totalBudgetMs in 1..60_000) }
    private val budget = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
    private val deadline = budget.schedule({ socket.close() },totalBudgetMs,java.util.concurrent.TimeUnit.MILLISECONDS)
    fun handoff() { deadline.cancel(false); budget.shutdownNow() }
    companion object {
        fun connect(socket: Socket, address: java.net.SocketAddress, totalBudgetMs: Long = 60_000): PairSocket {
            require(totalBudgetMs in 1..60_000)
            val start=System.nanoTime()
            try {
                socket.connect(address,minOf(10_000L,totalBudgetMs).toInt())
                val remaining=totalBudgetMs-java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start)
                if(remaining <= 0) throw java.net.SocketTimeoutException("pair_budget_expired")
                socket.soTimeout=remaining.toInt()
                return PairSocket(socket,remaining)
            } catch(e: Exception) { socket.close();throw e }
        }
    }
    private val input = DataInputStream(socket.getInputStream())
    private val output = DataOutputStream(socket.getOutputStream())

    fun configureTimeoutMs(timeout: Int) { socket.soTimeout = timeout }

    @Synchronized override fun send(type: Byte, payload: ByteArray) {
        require(type in PairEnrollment.COMMIT..PairEnrollment.REJECT && payload.size <= 8192) { "invalid_frame" }
        output.writeByte(type.toInt())
        output.writeInt(payload.size)
        output.write(payload)
        output.flush()
    }

    override fun receive(): PairEnrollment.Framed {
        val t = input.readByte()
        val len = input.readInt()
        if (len < 0 || len > 8192) throw IOException("invalid frame length $len")
        val payload = ByteArray(len).also(input::readFully)
        return PairEnrollment.Framed(t, payload)
    }

    override fun close() { handoff(); socket.close() }
}
