package dev.tvlink.receiver

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.util.Log
import dev.tvlink.protocol.AudioLifetime
import dev.tvlink.protocol.AudioPcm
import dev.tvlink.protocol.SecureLink
import java.io.Closeable
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Independent bounded receive/playback workers; underruns/errors only mute audio. */
internal class TvAudio(private val peer: SecureLink, private val request: Long, private val generation: Long,
    private val current: () -> Boolean, private val state: (String) -> Unit,
    private val evidence: dev.tvlink.diagnostics.AudioNumericJournal? = null,
    private val observerFactory: ((SecureLink) -> dev.tvlink.diagnostics.SessionVideoTcpObserver?)? = null, private val udpEnabled: Boolean = false, private val parentSession: String = "", private val debugTransport: Boolean = false,
    private val receiveObserverFactory: (() -> dev.tvlink.diagnostics.AudioReceiveJournal?)? = null) : TvAudioWorker {
    private val eofIntent=dev.tvlink.protocol.AudioEofIntent()
    override fun normalIntent() { eofIntent.normal();evidence?.row(80,a=1) }
    override fun owns(channel: SecureLink)=peer===channel
    private val cleanupOk=AtomicBoolean(true)
    override fun closeAndAwait(): Boolean {
        close()
        val deadline=System.nanoTime()+2_000_000_000L
        for(t in listOf(player,receiver,controlWatcher)) {
            val remaining=(deadline-System.nanoTime())/1_000_000L
            if(remaining<=0 || !dev.tvlink.protocol.MediaThreadHandoff.stopped(t,remaining.coerceAtMost(2000),2000)) return false
        }
        return workers.get()==0 && cleanupOk.get()
    }
    private val workers=java.util.concurrent.atomic.AtomicInteger(2)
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
    private val guard=AudioLifetime(request,generation)
    private val queue=ArrayBlockingQueue<Pair<Long,AudioPcm.Chunk>>(4)
    private val udp=AtomicReference<dev.tvlink.protocol.UdpAudioTransport?>()
    private val transportReady=java.util.concurrent.CountDownLatch(if(udpEnabled) 1 else 0)
    private var controlWatcher: Thread?=null
    private val track=AtomicReference<AudioTrack?>()
    private var receiver: Thread?=null
    private var player: Thread?=null
    override fun discardUnstarted() { close();evidence?.close() }
    override fun start() {
        if(!udpEnabled) { if(debugTransport)report("DEBUG_UDP_DECLINED_TCP");observeAuthenticated(peer) }
        player=Thread({
            val epoch=dev.tvlink.protocol.AudioPlaybackEpoch()
            var fresh: dev.tvlink.protocol.PcmFreshQueue?=null
            var submitted=0L;var nonzero=0L;var stale=0L;var energy=0.0;var playedChunks=0L;var sourceAnchor=-1L;var localAnchor=-1L;var negativeRebases=0L
            try {
                check(transportReady.await(5000,TimeUnit.MILLISECONDS) && !ended.get() && current()) { "AUDIO_TRANSPORT_NOT_READY" }
                val min=AudioTrack.getMinBufferSize(AudioPcm.RATE,AudioFormat.CHANNEL_OUT_STEREO,AudioFormat.ENCODING_PCM_16BIT)
                check(min>0 && min<=AudioPcm.FRAME_BYTES*8) { "UNSUPPORTED_TRACK_BUFFER" }
                val t=AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(AudioPcm.RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                    .setBufferSizeInBytes(maxOf(min,AudioPcm.FRAME_BYTES*2)).setTransferMode(AudioTrack.MODE_STREAM).build()
                track.set(t);check(t.state==AudioTrack.STATE_INITIALIZED)
                if(ended.get() || !current())return@Thread
                t.play();epoch.transition();fresh=if(!udpEnabled)dev.tvlink.protocol.PcmFreshQueue(t.bufferSizeInFrames,generation).also { it.reset(epoch.epoch) } else null;evidence?.row(30,a=epoch.epoch,b=0,c=t.bufferSizeInFrames.toLong(),d=epoch.resets);report("INITIALIZING_PLAYBACK")
                Log.i("TvLinkAudio","trackBufferFrames=${t.bufferSizeInFrames} minBufferBytes=$min rate=${t.sampleRate} appQueuedChunksMax=4 maxQueuedAgeMs=80")
                val sampleDeadline=dev.tvlink.protocol.AudioSampleDeadline(System.nanoTime())
                while(!ended.get() && current()) {
                    val item=queue.poll(100,TimeUnit.MILLISECONDS)
                    if(item==null) { check(!sampleDeadline.expired(System.nanoTime())) { "AUDIO_NO_SAMPLES" };continue }
                    sampleDeadline.sample(System.nanoTime())
                    try {
                        val now=System.nanoTime()
                        if(evidence!=null && item.second.sequence%10==0L)evidence?.row(21,item.second.sequence,item.second.sourceNs,item.first,now,queue.size.toLong(),stale)
                        if(now<item.first || now-item.first>=AudioPcm.MAX_AGE_NS) { stale++;item.second.pcm.fill(0);continue }
                        val c=item.second
                        if(ended.get() || !current() || c.generation!=generation) { c.pcm.fill(0);continue }
                        if(sourceAnchor<0) { sourceAnchor=c.sourceNs;localAnchor=item.first }
                        val error=AudioPcm.relativeError(c.sourceNs,sourceAnchor,item.first,localAnchor)
                        // Relative clock drift/transport change only; this is NOT absolute A/V latency.
                        val action=dev.tvlink.protocol.AudioAnchorPolicy.decide(error)
                        if(action!=dev.tvlink.protocol.AudioAnchorPolicy.Action.PASS) {
                            val reason=if(action==dev.tvlink.protocol.AudioAnchorPolicy.Action.REBASE_NEGATIVE)4L else 1L
                            if(reason==4L)negativeRebases++
                            // Unsampled: old signed error, reason, new local anchor, cumulative rebases.
                            // The new source anchor is the row's receipt field (phone pipe time).
                            evidence?.row(31,c.sequence,c.sourceNs,error,reason,item.first,negativeRebases)
                        }
                        if(action==dev.tvlink.protocol.AudioAnchorPolicy.Action.REBASE_NEGATIVE) {
                            sourceAnchor=c.sourceNs;localAnchor=item.first
                            // Catch-up after a late anchor is not stale PCM; keep this chunk and track.
                        }
                        if(action==dev.tvlink.protocol.AudioAnchorPolicy.Action.RESET_LATE) {
                            sourceAnchor=c.sourceNs;localAnchor=item.first;stale++;c.pcm.fill(0)
                            if(!udpEnabled) {
                                val head=epoch.head(t.playbackHeadPosition)
                                val decisionNow=System.nanoTime()
                                val proof=fresh!!.prove(head,epoch.epochSubmitted,epoch.epoch,decisionNow,
                                    !ended.get() && current() && c.generation==generation)
                                // Four fixed fragments per positive event. Original row31 retains its meaning.
                                evidence?.row(32,c.sequence,c.sourceNs,item.first,now,now-item.first,error)
                                evidence?.row(33,c.sequence,c.sourceNs,head,epoch.epoch,epoch.epochSubmitted,proof.queued)
                                evidence?.row(34,c.sequence,c.sourceNs,proof.oldestReceipt,if(proof.covered)1 else 0,proof.reason.code,proof.action.code)
                                evidence?.row(35,c.sequence,c.sourceNs,decisionNow,proof.ranges.toLong(),fresh!!.capacity.toLong(),generation)
                                if(proof.action!=dev.tvlink.protocol.PcmFreshQueue.Action.RESET_LATE)continue
                            }
                            t.pause();epoch.transition();evidence?.row(30,c.sequence,c.sourceNs,epoch.epoch,1,epoch.epochSubmitted,epoch.resets)
                            t.flush();epoch.transition(true);evidence?.row(30,c.sequence,c.sourceNs,epoch.epoch,2,epoch.epochSubmitted,epoch.resets)
                            t.play();epoch.transition();fresh?.reset(epoch.epoch);evidence?.row(30,c.sequence,c.sourceNs,epoch.epoch,3,epoch.epochSubmitted,epoch.resets);continue
                        }
                        var offset=0
                        val deadline=now+AudioPcm.MAX_AGE_NS
                        while(offset<c.pcm.size && !ended.get() && current() && c.generation==generation) {
                            if(!udpEnabled)fresh!!.prune(epoch.head(t.playbackHeadPosition),epoch.epochSubmitted,epoch.epoch)
                            val writeBegin=System.nanoTime()
                            check(writeBegin<deadline) { "AUDIO_TRACK_BACKPRESSURE" }
                            val n=t.write(c.pcm,offset,c.pcm.size-offset,AudioTrack.WRITE_NON_BLOCKING)
                            val writeEnd=System.nanoTime()
                            if(n>0) {
                                fresh?.written(epoch.epoch,c.generation,c.sequence,epoch.epochSubmitted,n,item.first,writeEnd,
                                    !ended.get() && current(),offset)
                                if(n%4==0)epoch.submit((n/4).toLong())
                            }
                            if(evidence!=null && c.sequence%10==0L)evidence?.row(22,c.sequence,c.sourceNs,writeBegin,writeEnd,n.toLong(),epoch.epoch)
                            check(n>=0) { "AUDIO_TRACK_WRITE_$n" }
                            check(n%4==0) { "AUDIO_TRACK_PARTIAL_FRAME" }
                            if(n==0) { check(System.nanoTime()<deadline) { "AUDIO_TRACK_BACKPRESSURE" };Thread.sleep(2) } else offset+=n
                        }
                        if(offset!=c.pcm.size || ended.get() || !current())continue
                        submitted+=offset/4
                        if(c.pcm.any { it.toInt()!=0 }) nonzero++
                        val rms=AudioPcm.rms(c.pcm);energy+=rms*rms;playedChunks++
                        c.pcm.fill(0)
                        if(evidence!=null && c.sequence%10==0L) {
                            val head=epoch.head(t.playbackHeadPosition)
                            evidence?.row(23,c.sequence,c.sourceNs,epoch.epoch,epoch.epochSubmitted,head,epoch.queued(head))
                            val ts=AudioTimestamp();val valid=t.getTimestamp(ts)
                            evidence?.row(24,c.sequence,c.sourceNs,if(valid)ts.framePosition else -1,if(valid)ts.nanoTime else -1,t.underrunCount.toLong(),(t.routedDevice?.type ?: -1).toLong())
                            evidence?.row(25,c.sequence,c.sourceNs,error,epoch.lifetimeSubmitted,epoch.resets,t.bufferSizeInFrames.toLong())
                        }
                        if(c.sequence%100==0L) {
                            val ts=AudioTimestamp();val has=t.getTimestamp(ts)
                            report(if(t.playbackHeadPosition>0) "PLAYBACK_HEAD_ADVANCING_UNVERIFIED_AUDIBLE" else "INITIALIZING_PLAYBACK")
                            Log.i("TvLinkAudio","lifetimeSubmitted=${epoch.lifetimeSubmitted} epoch=${epoch.epoch} epochSubmitted=${epoch.epochSubmitted} resets=${epoch.resets} framesSubmitted=$submitted rmsCumulative=${kotlin.math.sqrt(energy/playedChunks)} nonzeroChunks=$nonzero stale=$stale head=${t.playbackHeadPosition.toLong() and 0xffffffffL} timestamp=$has timestampFrame=${if(has)ts.framePosition else -1} timestampNs=${if(has)ts.nanoTime else -1} underruns=${t.underrunCount} routedDeviceType=${t.routedDevice?.type ?: -1} sourceAnchorPhonePipeNs=$sourceAnchor localAnchorNs=$localAnchor relativeAnchorErrorNs=$error clock=tv_monotonic avAbsoluteSync=unverified")
                        }
                    } finally { item.second.pcm.fill(0) }
                }
            } catch(e: Exception) { if(!ended.get()) report(if(e.message?.startsWith("UNSUPPORTED")==true) "UNSUPPORTED_PLAYBACK" else "FAILED_PLAYBACK_${e.javaClass.simpleName}") }
            finally {
                close()
                track.getAndSet(null)?.let { t ->
                    runCatching { t.stop() }.onSuccess { epoch.transition();evidence?.row(30,a=epoch.epoch,b=4,c=epoch.epochSubmitted,d=epoch.resets) }
                    runCatching { t.flush() }.onSuccess { epoch.transition(true);evidence?.row(30,a=epoch.epoch,b=5,c=epoch.epochSubmitted,d=epoch.resets) }
                    val released=runCatching { t.release() }.isSuccess
                    cleanupOk.set(released)
                    evidence?.row(91,a=if(released)1 else 0,b=epoch.lifetimeSubmitted,c=stale,d=epoch.resets)
                }
                fresh?.close()
                workerExited()
            }
        },"tvlink-audio-play").apply { start() }
        receiver=Thread({
            var dropped=0L
            var receiveObserver: dev.tvlink.diagnostics.AudioReceiveJournal? = null
            val timing=SecureLink.ReadTiming()
            var lastUdpDrops=0L;var lastUdpRejects=0L
            try {
                if(udpEnabled) {
                    val transport=dev.tvlink.protocol.UdpAudioTransport(dev.tvlink.protocol.UdpAudioTransport.binding(parentSession,request,generation),current=current)
                    udp.set(transport)
                    if(ended.get() || !current()) { transport.close();return@Thread }
                    transport.tv(peer)
                    if(!ended.get() && current()) {
                        receiveObserver=runCatching { receiveObserverFactory?.invoke() }.getOrNull()
                        runCatching { transport.observe(receiveObserver) }
                    }
                    report("DEBUG_UDP_NEGOTIATED_AUDIBLE_UNVERIFIED")
                    workers.incrementAndGet()
                    controlWatcher=Thread({
                        try { peer.read().bytes.fill(0);if(!ended.get() && current())report("FAILED_UDP_CONTROL_RECORD") }
                        catch(e: Exception) {
                            val normal=if(e is java.io.EOFException && !ended.get()) runCatching { eofIntent.awaitNormal() }.getOrDefault(false) else false
                            if(!ended.get() && current() && !normal)report("FAILED_UDP_CONTROL_${e.javaClass.simpleName}")
                        } finally { close();workerExited() }
                    },"tvlink-audio-udp-control").apply { start() }
                    transportReady.countDown()
                }
                while(!ended.get() && current()) {
                    tcp?.io(true,-1,-1,1)
                    val transport=udp.get()
                    val c: AudioPcm.Chunk
                    val receiveStart=System.nanoTime()
                    if(transport!=null) {
                        val received=transport.receive()
                        if(received==null) {
                            if(transport.droppedChunks!=lastUdpDrops || transport.rejectedPackets!=lastUdpRejects) {
                                lastUdpDrops=transport.droppedChunks;lastUdpRejects=transport.rejectedPackets
                                evidence?.row(41,a=transport.packets,b=lastUdpDrops,c=lastUdpRejects,d=1)
                            }
                            continue
                        }
                        c=received
                        if(!guard.accept(request,c.generation,c.sequence,current())) {
                            receiveObserver?.handoff(transport.receiveAttempt,c.sequence,System.nanoTime(),queue.size.toLong(),dropped,request,generation,true)
                            c.pcm.fill(0);continue
                        }
                    } else {
                        val msg=try { peer.read(if(evidence!=null)timing else null) } finally { tcp?.io(false,-1,-1,1) }
                        check(msg.type==SecureLink.Type.AUDIO_PCM && msg.request==request) { "WRONG_AUDIO_CHANNEL" }
                        c=AudioPcm.parse(msg.bytes,generation);msg.bytes.fill(0)
                        check(guard.accept(msg.request,c.generation,c.sequence,current())) { "STALE_AUDIO" }
                        tcp?.io(false,c.sequence,c.sourceNs,1)
                    }
                    val item=System.nanoTime() to c
                    if(evidence!=null && c.sequence%10==0L) {
                        if(transport!=null) {
                            evidence.row(42,c.sequence,c.sourceNs,receiveStart,item.first,transport.packets,transport.droppedChunks)
                            evidence.row(41,c.sequence,c.sourceNs,transport.packets,transport.droppedChunks,transport.rejectedPackets,0)
                        } else evidence.row(20,c.sequence,c.sourceNs,timing.startNs,timing.readNs,timing.decryptNs,item.first)
                    }
                    synchronized(queue) {
                        if(ended.get()) c.pcm.fill(0)
                        else if(!queue.offer(item)) { queue.poll()?.second?.pcm?.fill(0);dropped++;queue.offer(item) }
                    }
                    if(transport!=null) receiveObserver?.handoff(transport.receiveAttempt,c.sequence,System.nanoTime(),queue.size.toLong(),dropped,request,generation)
                    if(evidence!=null && c.sequence%10==0L)evidence?.row(26,c.sequence,c.sourceNs,item.first,queue.size.toLong(),dropped,0)
                    if(c.sequence%100==0L)Log.i("TvLinkAudio","receivedSeq=${c.sequence} queueDrops=$dropped")
                }
            } catch(e: Exception) {
                val normal=if(e is java.io.EOFException && !ended.get()) runCatching { eofIntent.awaitNormal() }.getOrDefault(false) else false
                evidence?.row(81,a=if(e is java.io.EOFException)1 else 0,b=if(normal)1 else 0,c=if(ended.get())1 else 0)
                if(!ended.get() && current() && !normal)report("FAILED_RECEIVE_${e.javaClass.simpleName}")
            }
            finally { receiveObserver?.close();evidence?.row(90,a=1,b=dropped);close();workerExited() }
        },"tvlink-audio-receive").apply { start() }
    }
    override fun close() {
        if(!ended.compareAndSet(false,true))return
        transportReady.countDown();udp.getAndSet(null)?.close()
        controlWatcher?.interrupt()
        guard.close();tcpLifecycle.closeSocket { peer.close() };synchronized(queue) { queue.forEach { it.second.pcm.fill(0) };queue.clear() }
        receiver?.interrupt();player?.interrupt()
        // Track release is owned by the player; no race between write and release.
    }
}
