package dev.tvlink.diagnostics

import dev.tvlink.protocol.TcpInfo
import java.io.Closeable
import java.io.File
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** New normal-session opt-in only. No inspect/prove/claim/reserve or media liveness budget. */
internal class SessionVideoTcpObserver(private val socket: Socket, private val output: File,
    private val request: Long, private val generation: Long, private val audio: Boolean = false) : Closeable, dev.tvlink.protocol.AudioTcpLifecycle.Observer {
    private val ended=AtomicBoolean()
    private val descriptor=AppTcpDiagnostics.SocketObserver(socket)
    private val ioStart=AtomicLong(-1)
    private val ioEnd=AtomicLong(-1)
    private val frame=AtomicLong(-1)
    private val pts=AtomicLong(-1)
    private val stage=AtomicLong(1)
    private var worker: Thread?=null
    fun io(begin: Boolean, au: Long = -1, presentationUs: Long = -1, ioStage: Long = 1) {
        stage.set(ioStage)
        if(begin)ioStart.set(System.nanoTime()) else ioEnd.set(System.nanoTime())
        if(audio || au>=0)frame.set(au)
        if(audio || presentationUs>=0)pts.set(presentationUs)
    }
    fun start() {
        runCatching { worker=Thread({
            var rows=0;var skipped=0L
            val start=System.nanoTime()
            val window=dev.tvlink.protocol.SessionTcpWindow(true,start)
            try {
                output.outputStream().bufferedWriter(Charsets.US_ASCII).use { out ->
                    while(!ended.get() && !socket.isClosed && rows<600 && System.nanoTime()-start<60_000_000_000L) {
                        val ns=System.nanoTime();if(!window.admit(ns))break;val sample=descriptor.snapshot(request,ns);rows++
                        val missing=TcpInfo.Field.entries.filter { it !in sample.reading.fields }.joinToString(",") { "\"${it.name.lowercase()}\"" }
                        val seqKey=if(audio) "chunkSeq" else "au"
                        val timeKey=if(audio) "pipeReceiptNs" else "ptsUs"
                        val identity=if(audio) "\"kind\":\"audio_tcp\",\"timestampBasis\":\"phone_pipe_receipt_not_capture_PTS\"," else ""
                        out.write("{$identity\"schema\":1,\"clock\":\"local_System.nanoTime_ns\",\"request\":$request,\"generation\":$generation,\"seq\":$rows,\"startNs\":$ns,\"endNs\":${sample.endNs},\"sampleCostNs\":${sample.endNs-ns},\"skippedPeriods\":$skipped,\"ioStage\":${stage.get()},\"ioStartNs\":${ioStart.get()},\"ioEndNs\":${ioEnd.get()},\"$seqKey\":${frame.get()},\"$timeKey\":${pts.get()},\"errno\":${if(sample.reading.optlen<0)-sample.reading.optlen else 0},${sample.reading.json()},\"missing\":[$missing]}\n")
                        out.flush()
                        val cost=System.nanoTime()-ns
                        if(cost>100_000_000L)skipped+=cost/100_000_000L
                        // A fresh 100 ms interval after work; never catch-up/burst on delayed IO.
                        Thread.sleep(100)
                    }
                    out.write("{\"footer\":true,\"rows\":$rows,\"skippedPeriods\":$skipped,\"closed\":${ended.get()},\"captureIncompleteOnWriteFailure\":false}\n")
                }
            } catch(_: InterruptedException) { /* stop is explicit; incomplete footer remains detectable */ }
            catch(e: Exception) { android.util.Log.w("TvLinkTcp","observerFailed=${e.javaClass.simpleName} rows=$rows") }
        },if(audio) "tvlink-session-audio-tcp" else "tvlink-session-video-tcp").apply { isDaemon=true;start() } }.onFailure { android.util.Log.w("TvLinkTcp","observerStartFailed=${it.javaClass.simpleName}") }
    }
    override fun close() { ended.set(true) }
    override fun afterSocketClose() { close();descriptor.afterSocketClose() }
}
