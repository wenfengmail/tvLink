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
    private val observerFactory: ((SecureLink) -> dev.tvlink.diagnostics.SessionVideoTcpObserver?)? = null, private val udpEnabled: Boolean = false, private val debugTransport: Boolean = false,
    private val localSuppressionProbe: Boolean = false, private val sourceAppOpsContext: android.content.Context? = null,
    private val sourceAudioSession: Boolean = false) : PhoneAudioWorker {
    private val incarnation=android.os.Binder()
    private val cleanupOk=AtomicBoolean(true)
    override fun closeAndAwait(): Boolean {
        close()
        val deadline=System.nanoTime()+2_000_000_000L
        for(t in listOf(worker,reader,controlWatcher,classificationWorker,sourceAppOpsWorker)) {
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
    private val classificationOnce = if(BuildConfig.DEBUG && localSuppressionProbe && !udpEnabled && !debugTransport) AudioClassificationOnce() else null
    @Volatile private var classificationWorker: Thread?=null
    @Volatile private var sourceAppOpsWorker: Thread?=null
    @Volatile private var sourceAppOpsJournal: SourceAppOpsPhoneJournal?=null
    private val sourceAppOpsOnce=SourceAppOpsTriggerOnce()
    @Volatile private var sourceAppOpsStatus="PRE"
    @Volatile private var sourceSentAt=0L
    private fun sourceAppOpsAfterSent(sent: Long, nonzero: Long) {
        val context=sourceAppOpsContext ?: return
        synchronized(sourceAppOpsOnce) {
            if(!sourceAppOpsOnce.claim(sent,nonzero,true,!ended.get(),current())) return
            val candidate=Thread({
                var journal: SourceAppOpsPhoneJournal?=null
                try {
                    val activeJournal=synchronized(sourceAppOpsOnce) {
                        if(!current() || ended.get()) return@Thread
                        SourceAppOpsPhoneJournal(context,shell,sourceAudioSession).also { journal=it;sourceAppOpsJournal=it }
                    }
                    Log.i("TvLinkAudio","sourceAppOpsPhase=PRE sent=$sent nonzero=$nonzero notAudibleProof=true")
                    if(!current() || ended.get()) return@Thread
                    sourceAppOpsStatus=if(sourceAudioSession) shell.applySourceAudioSession(owner,incarnation,offer.request,offer.generation,sent,nonzero,activeJournal)
                        else shell.applySourceAppOps(owner,incarnation,offer.request,offer.generation,true,sent,nonzero,activeJournal)
                    Log.i("TvLinkAudio","sourceAppOps=$sourceAppOpsStatus baselineSent=$sent baselineNonzero=$nonzero notAudibleProof=true")
                    if(!current() || ended.get()) cleanupOk.compareAndSet(true,activeJournal.recoverNow())
                    if(sourceAudioSession && sourceAppOpsStatus=="APPLIED_CAPTURE_EFFECT_UNVERIFIED") {
                        var sequence=0L
                        var firstDispatchFailure=false
                        var dispatchPhase="wait"
                        try {
                            while(!ended.get() && current()) {
                                dispatchPhase="wait"
                                Thread.sleep(2000)
                                dispatchPhase="dispatch_guard"
                                var endedValue=-1;var currentValue=-1;var linkValue=-1;var sentDelta=-1L
                                if(ended.get().also { endedValue=if(it) 1 else 0 } ||
                                    (!current()).also { currentValue=if(it) 0 else 1 } ||
                                    (link.get()==null).also { linkValue=if(it) 0 else 1 } ||
                                    (android.os.SystemClock.elapsedRealtime()-sourceSentAt).also { sentDelta=it }>2000) {
                                    if(BuildConfig.DEBUG && !activeJournal.firstRenewFailure) {
                                        firstDispatchFailure=true
                                        Log.i("TvLinkAudio","FIRST_RENEW_RESULT side=phone phase=dispatch_guard seq=${sequence+1} ended=$endedValue current=$currentValue linkPresent=$linkValue sentDelta=$sentDelta phoneCalled=false")
                                    }
                                    break
                                }
                                dispatchPhase="shell_binder"
                                if(!shell.renewSourceAudioSession(owner,incarnation,offer.request,offer.generation,++sequence)) break
                                Log.i("TvLinkAudio","sourceAudioSession=RENEWED sequence=$sequence effectUnverified=true")
                            }
                        } catch(e: Exception) {
                            if(BuildConfig.DEBUG && !firstDispatchFailure && !activeJournal.firstRenewFailure)
                                Log.i("TvLinkAudio","FIRST_RENEW_RESULT side=phone phase=$dispatchPhase seq=$sequence errorClass=${e.javaClass.simpleName}")
                            throw e
                        } finally { if(!activeJournal.recoverNow()) cleanupOk.set(false) }
                    }
                } catch(_: Exception) {
                    sourceAppOpsStatus="RECOVERY_PENDING_API_UNKNOWN"
                    if(sourceAudioSession) {
                        Thread.interrupted()
                        journal?.let { if(!it.recoverNow()) cleanupOk.set(false) }
                        sourceAppOpsStatus=journal?.status ?: sourceAppOpsStatus
                    }
                    Log.w("TvLinkAudio","sourceAppOps=$sourceAppOpsStatus")
                }
                finally {
                    Thread.interrupted() // Our close interrupt must not skip cleanup acknowledgement.
                    try {
                        if(ended.get()) journal?.let {
                            if(!runCatching { it.closeAndAwait() }.getOrDefault(false)) cleanupOk.set(false)
                        }
                    } finally { workerExited() }
                }
            },"tvlink-audio-debug-source-appops")
            workers.incrementAndGet()
            sourceAppOpsWorker=candidate
            try { candidate.start() } catch(_: Exception) { workerExited();sourceAppOpsWorker=null }
        }
    }
    private fun classifyAfterSent(sent: Long) {
        val gate = classificationOnce ?: return
        synchronized(gate) {
            if(!gate.claim(sent, !ended.get(), current())) return
            workers.incrementAndGet()
            classificationWorker = Thread({
                try {
                    if(!ended.get() && current()) {
                        val result = runCatching { shell.observeLocalSuppressionCapability(owner, incarnation) }
                            .getOrElse { AudioClassification.Summary().apply { complete=false }.render(false,null) }
                        if(!ended.get() && current()) Log.i("TvLinkAudio", "localSuppressionProbe=$result observedAtPhase=after_100_sent targetLocalSuppressionAttempt=observation_only effectUnverified=1")
                    }
                } catch(_: Exception) {
                    // Diagnostics must never close or fail the media owner.
                } finally { workerExited() }
            }, "tvlink-audio-debug-classify")
            try { classificationWorker!!.start() }
            catch(_: Exception) { classificationWorker=null;workerExited() }
        }
    }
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
                    // Classification stays at 100; source admission waits for the first nonzero baseline.
                    if(seq==100L && classificationOnce != null) runCatching { classifyAfterSent(seq) }
                    if(sourceAppOpsContext!=null) {
                        sourceSentAt=android.os.SystemClock.elapsedRealtime()
                        sourceAppOpsAfterSent(seq,nonzero)
                    }
                    if(seq%100==0L) {
                        report(if(nonzero>0) { if(sourceAppOpsContext!=null) "CAPTURE_SAMPLES_SENT_EFFECT_UNVERIFIED" else "CAPTURE_SAMPLES_SENT_PHONE_ALSO_PLAYS" } else "SILENT_SAMPLES_SENT")
                        Log.i("TvLinkAudio","sentChunks=$seq nonzeroChunks=$nonzero dropped=${dropped.get()} rmsCumulative=${kotlin.math.sqrt(energy/seq)} pcmMbps=1.536 clock=phone_monotonic timestampBasis=pipe_receipt_not_capture_PTS notAudibleProof=true")
                        if(sourceAppOpsContext!=null) Log.i("TvLinkAudio","sourceAppOpsPhase=${sourceAppOpsJournal?.status ?: sourceAppOpsStatus} sent=$seq nonzero=$nonzero preDuringPostNumericOnly=true")
                    }
                }
            } catch(e: Exception) { if(!ended.get()) {
                val stage=Regex("STAGE_([0-7])(?:[^0-9]|$)").find(e.message ?: "")?.groupValues?.get(1) ?: "0"
                report("${if(e.message?.contains("UNSUPPORTED")==true) "UNSUPPORTED_AUDIO" else "FAILED_AUDIO"}_STAGE_$stage")
            } }
            finally {
                close()
                Thread.interrupted() // close may interrupt this worker; cleanup must still acknowledge release.
                if(!runCatching { shell.closeTargetAudioIncarnation(owner,incarnation) }.getOrDefault(false)) cleanupOk.set(false)
                sourceAppOpsJournal?.let { j ->
                    if(!j.recoverNow()) cleanupOk.set(false)
                    if(!j.closeAndAwait()) cleanupOk.set(false)
                    sourceAppOpsStatus="POST_RESTORE_EFFECT_UNVERIFIED"
                }
                evidence?.row(90,a=1,b=seq,c=dropped.get());workerExited()
                offer.erase()
            }
        },"tvlink-audio-send").apply { start() }
    }
    override fun close() {
        synchronized(sourceAppOpsOnce) {
            if(!ended.compareAndSet(false,true))return
            sourceAppOpsOnce.cancel()
            sourceAppOpsWorker?.interrupt()
        }
        classificationOnce?.let { gate -> synchronized(gate) { gate.cancel();classificationWorker?.interrupt() } }
        udp.getAndSet(null)?.close()
        tcpLifecycle.closeSocket { link.getAndSet(null)?.close();runCatching { socket.close() } };runCatching { pipe.getAndSet(null)?.close() }
        synchronized(chunks) { chunks.forEach { it.second.fill(0) };chunks.clear() }
        offer.erase()
        reader?.interrupt();worker?.interrupt();controlWatcher?.interrupt()
    }
}
