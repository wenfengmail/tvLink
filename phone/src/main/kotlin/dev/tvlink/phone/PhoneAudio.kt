package dev.tvlink.phone

import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import dev.tvlink.protocol.AudioOffer
import dev.tvlink.protocol.AudioPcm
import dev.tvlink.protocol.SecureLink
import java.io.Closeable
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** All Binder/read/write work stays off video, input and control workers. */
internal class PhoneAudio(private val shell: IShellDiagnostics, private val owner: IBinder,
    private val offer: AudioOffer, private val address: InetAddress, private val current: () -> Boolean,
    private val state: (String) -> Unit, private val evidence: dev.tvlink.diagnostics.AudioNumericJournal? = null,
    private val observerFactory: ((SecureLink) -> dev.tvlink.diagnostics.SessionVideoTcpObserver?)? = null, private val udpEnabled: Boolean = false, private val debugTransport: Boolean = false) : PhoneAudioWorker {
    private val incarnation=android.os.Binder()
    private val cleanupOk=AtomicBoolean(true)
    override fun closeAndAwait(): Boolean {
        close()
        val deadline=System.nanoTime()+2_000_000_000L
        for(t in listOf(worker,reader,controlWatcher)) {
            val remaining=(deadline-System.nanoTime())/1_000_000L
            if(remaining<=0 || !dev.tvlink.protocol.MediaThreadHandoff.stopped(t,remaining.coerceAtMost(2000),2000)) return false
        }
        return workers.get()==0 && cleanupOk.get()
    }
    private val workers=java.util.concurrent.atomic.AtomicInteger(1)
    private fun workerExited() { if(workers.decrementAndGet()==0)evidence?.close() }
    private val tcpLifecycle=dev.tvlink.protocol.AudioTcpLifecycle<dev.tvlink.diagnostics.SessionVideoTcpObserver>()
    private val tcp get() = tcpLifecycle.observer
    private fun observeAuthenticated(peer: SecureLink) {
        tcpLifecycle.attach(!ended.get() && current()) { observerFactory?.invoke(peer) }
    }
    private fun report(text: String) {
        state(if(udpEnabled && !text.startsWith("DEBUG_") && !dev.tvlink.protocol.AudioStatusGate.terminal(text)) "DEBUG_UDP_$text" else text)
    }
    private val ended=AtomicBoolean()
    private val socket=Socket()
    private val link=AtomicReference<SecureLink?>()
    private val udp=AtomicReference<dev.tvlink.protocol.UdpAudioTransport?>()
    private val pipe=AtomicReference<ParcelFileDescriptor?>()
    private val chunks=ArrayBlockingQueue<Pair<Long,ByteArray>>(4)
    private var reader: Thread?=null
    private var worker: Thread?=null
    private var controlWatcher: Thread?=null
    override fun discardUnstarted() { close();evidence?.close() }
    override fun start() {
        worker=Thread({
            var seq=0L;val dropped=java.util.concurrent.atomic.AtomicLong();var nonzero=0L;var energy=0.0
            try {
                report("INITIALIZING")
                check(current() && !ended.get())
                val peer=offer.connect(socket,address,5000);link.set(peer)
                check(current() && !ended.get())
                if(udpEnabled) {
                    val transport=dev.tvlink.protocol.UdpAudioTransport(dev.tvlink.protocol.UdpAudioTransport.binding(offer.session,offer.request,offer.generation),current)
                    udp.set(transport)
                    if(ended.get() || !current()) { transport.close();return@Thread }
                    transport.phone(peer)
                    report("DEBUG_UDP_NEGOTIATED_AUDIBLE_UNVERIFIED")
                    workers.incrementAndGet()
                    controlWatcher=Thread({
                        try { peer.read().bytes.fill(0);if(!ended.get() && current())report("FAILED_UDP_CONTROL_RECORD") }
                        catch(e: Exception) { if(!ended.get() && current())report("FAILED_UDP_CONTROL_${e.javaClass.simpleName}") }
                        finally { close();workerExited() }
                    },"tvlink-audio-udp-control").apply { start() }
                } else { if(debugTransport)report("DEBUG_UDP_DECLINED_TCP");observeAuthenticated(peer) }
                check(current() && !ended.get())
                val fd=shell.openTargetAudioIncarnation(owner,incarnation);pipe.set(fd)
                if(ended.get() || !current()) { fd.close();return@Thread }
                workers.incrementAndGet()
                reader=Thread({
                    try {
                        var pipeSeq=0L
                        ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
                            while(!ended.get() && current()) {
                                val readStart=System.nanoTime()
                                val b=ByteArray(AudioPcm.FRAME_BYTES);var offset=0
                                while(offset<b.size) { val n=input.read(b,offset,b.size-offset);check(n>0);offset+=n }
                                val item=System.nanoTime() to b
                                if(pipeSeq++%5==0L)evidence?.row(10,pipeSeq-1,item.first,readStart,item.first,chunks.size.toLong(),dropped.get())
                                synchronized(chunks) {
                                    if(ended.get()) b.fill(0)
                                    else if(!chunks.offer(item)) { chunks.poll()?.second?.fill(0);dropped.incrementAndGet();chunks.offer(item) }
                                }
                            }
                        }
                    } catch(e: Exception) { if(!ended.get()) report("FAILED_CAPTURE_READ_STAGE_7") }
                    finally { close();workerExited() }
                },"tvlink-audio-pipe").apply { start() }
                var lastChunkNs=System.nanoTime()
                while(!ended.get() && current()) {
                    val chunk=chunks.poll(100,TimeUnit.MILLISECONDS)
                    if(chunk == null) { check(System.nanoTime()-lastChunkNs<2_000_000_000L) { "AUDIO_NO_SAMPLES" };continue }
                    lastChunkNs=System.nanoTime()
                    if(lastChunkNs-chunk.first>=AudioPcm.MAX_AGE_NS) { dropped.incrementAndGet();chunk.second.fill(0);continue }
                    if(chunk.second.any { it.toInt()!=0 }) nonzero++
                    val rms=AudioPcm.rms(chunk.second);energy+=rms*rms
                    val sentSeq=seq++
                    val packStart=System.nanoTime()
                    try {
                        val transport=udp.get()
                        if(transport!=null) {
                            val beforePackets=transport.packets
                            try { transport.send(sentSeq,chunk.first,chunk.second) }
                            finally {
                                val writeEnd=System.nanoTime()
                                if(sentSeq%5==0L || transport.packets-beforePackets!=2L) {
                                    evidence?.row(11,sentSeq,chunk.first,packStart,writeEnd,chunks.size.toLong(),dropped.get())
                                    evidence?.row(40,sentSeq,chunk.first,packStart,writeEnd,transport.packets,transport.packets-beforePackets)
                                }
                            }
                        } else {
                            val payload=AudioPcm.encode(offer.generation,sentSeq,chunk.first,chunk.second)
                            if(sentSeq%5==0L)evidence?.row(11,sentSeq,chunk.first,packStart,System.nanoTime(),chunks.size.toLong(),dropped.get())
                            tcp?.io(true,sentSeq,chunk.first,2)
                            try {
                                peer.write(SecureLink.Type.AUDIO_PCM,offer.request,payload,frame=sentSeq,observe=if(evidence!=null && sentSeq%5==0L) ({ m ->
                                    evidence.row(12,sentSeq,chunk.first,m.packNs,m.encryptNs,m.writeNs,m.flushNs)
                                    evidence.row(13,sentSeq,chunk.first,m.ioStartNs,m.waitNs,m.elapsedNs,if(m.outcome=="ok") 0 else 1)
                                }) else null)
                            } finally { tcp?.io(false,sentSeq,chunk.first,2);payload.fill(0) }
                        }
                    } finally { chunk.second.fill(0) }
                    if(seq%100==0L) {
                        report(if(nonzero>0) "CAPTURE_SAMPLES_SENT_PHONE_ALSO_PLAYS" else "SILENT_SAMPLES_SENT")
                        Log.i("TvLinkAudio","sentChunks=$seq nonzeroChunks=$nonzero dropped=${dropped.get()} rmsCumulative=${kotlin.math.sqrt(energy/seq)} pcmMbps=1.536 clock=phone_monotonic timestampBasis=pipe_receipt_not_capture_PTS notAudibleProof=true")
                    }
                }
            } catch(e: Exception) { if(!ended.get()) {
                val stage=Regex("STAGE_([0-7])(?:[^0-9]|$)").find(e.message ?: "")?.groupValues?.get(1) ?: "0"
                report("${if(e.message?.contains("UNSUPPORTED")==true) "UNSUPPORTED_AUDIO" else "FAILED_AUDIO"}_STAGE_$stage")
            } }
            finally {
                close()
                Thread.interrupted() // close may interrupt this worker; cleanup must still acknowledge release.
                cleanupOk.set(runCatching { shell.closeTargetAudioIncarnation(owner,incarnation) }.getOrDefault(false))
                evidence?.row(90,a=1,b=seq,c=dropped.get());workerExited()
                offer.erase()
            }
        },"tvlink-audio-send").apply { start() }
    }
    override fun close() {
        if(!ended.compareAndSet(false,true))return
        udp.getAndSet(null)?.close()
        tcpLifecycle.closeSocket { link.getAndSet(null)?.close();runCatching { socket.close() } };runCatching { pipe.getAndSet(null)?.close() }
        synchronized(chunks) { chunks.forEach { it.second.fill(0) };chunks.clear() }
        offer.erase()
        reader?.interrupt();worker?.interrupt();controlWatcher?.interrupt()
    }
}
