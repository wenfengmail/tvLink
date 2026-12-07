package dev.tvlink.receiver

import android.media.*
import dev.tvlink.protocol.*
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/** Synthetic local diagnostic only. Track release is exclusively player owned. */
internal class LocalAudioHarness(private val dir: File, private val variant: LocalAudioVariant, private val done: () -> Unit) {
    private class Item(val index: Int, val pcm: ByteArray) { var emit=0L;var receipt=0L }
    private val items=Array(LocalAudioPolicy.COUNT) { Item(it,LocalAudioPolicy.fixture(it)) }
    private val emitRows=Array(LocalAudioPolicy.COUNT) { LongArray(9) }
    private val playRows=Array(LocalAudioPolicy.COUNT) { LongArray(26+LocalAudioPolicy.ATTEMPTS*5) }
    private val queue=ArrayBlockingQueue<Item>(4)
    private val stop=AtomicBoolean();private val sourceDone=AtomicBoolean()
    private val track=AtomicReference<AudioTrack?>();private val inWrite=AtomicLong()
    private val lifecycleLock=Any()
    private val failure=AtomicLong();private val drops=AtomicLong();private val stale=AtomicLong()
    private val writes=AtomicLong();private val writeLoss=AtomicLong()
    private var origin=0L;private var first=0L;private var cutoff=0L
    private var producer: Thread?=null;private var player: Thread?=null
    private val emptyPolls=LongArray(128*4);private var emptyPollCount=0;private var emptyPollLoss=0
    private var startupUnderruns=-1;private var firstPcmUnderruns=-1
    private var firstPcm=0L;private var playNs=0L;private var minBuffer=0;private var buffer=0
    private val cleanup=LongArray(15)
    private var released=false;private var cancelUnsupported=false;private var endNs=0L
    fun stop() { stop.set(true);producer?.interrupt();player?.interrupt() }
    private fun waitUntil(due: Long) {
        while(!stop.get()) { val left=due-System.nanoTime();if(left<=0)return;LockSupport.parkNanos(minOf(left,2_000_000L));if(Thread.interrupted())return }
    }
    fun start() {
        check(dir.mkdir())
        val digest=MessageDigest.getInstance("SHA-256");items.forEach { digest.update(it.pcm) }
        File(dir,"fixture.json").writeText("{\"sha256\":\"${digest.digest().joinToString("") { "%02x".format(it) }}\",\"variant\":\"${variant.name}\",\"synthetic\":true}\n")
        origin=System.nanoTime();first=origin+LocalAudioPolicy.DELAY;cutoff=first+LocalAudioPolicy.DURATION
        producer=Thread({
            try {
                var index=0
                while(index<items.size && !stop.get()) {
                    waitUntil(first+index*LocalAudioPolicy.PERIOD)
                    val now=System.nanoTime();if(stop.get() || now>=cutoff)break
                    val slot=LocalAudioPolicy.slot(first,now).coerceAtMost(items.lastIndex)
                    while(index<slot) { emitRows[index][0]=1;emitRows[index][1]=index.toLong();emitRows[index][2]=first+index*LocalAudioPolicy.PERIOD;emitRows[index][3]=now;emitRows[index][8]=1;index++ }
                    val item=items[index];item.emit=System.nanoTime();item.receipt=System.nanoTime()
                    val r=emitRows[index];r[0]=1;r[1]=index.toLong();r[2]=first+index*LocalAudioPolicy.PERIOD;r[3]=item.emit;r[4]=item.receipt
                    synchronized(queue) { if(!stop.get()) { if(!queue.offer(item)) { queue.poll();drops.incrementAndGet();check(queue.offer(item)) };r[5]=queue.size.toLong() } }
                    r[6]=drops.get();r[7]=System.nanoTime();index++
                }
                waitUntil(cutoff)
            } catch(e: Exception) { if(!stop.get())failure.compareAndSet(0,1) }
            finally { sourceDone.set(true) }
        },"local-audio-producer")
        player=Thread({ play() },"local-audio-player")
        player!!.start();producer!!.start()
        Thread({
            while(player!!.isAlive && !stop.get()) {
                val now=System.nanoTime();val begin=inWrite.get()
                if(now>=cutoff || (begin>0 && now-begin>=AudioPcm.MAX_AGE_NS)) {
                    if(now<cutoff)failure.compareAndSet(0,2)
                    stop();break
                }
                LockSupport.parkNanos(2_000_000L)
            }
            stop()
            // pause is the documented cancellation for a blocking write; never release here.
            val cancel=Thread({ synchronized(lifecycleLock) { if(inWrite.get()>0)runCatching { track.get()?.pause() }.onFailure { failure.compareAndSet(0,3) } } },"local-audio-cancel")
            cancel.start();cancel.join(500)
            producer!!.join(1000);player!!.join(1000)
            cancelUnsupported=player!!.isAlive || producer!!.isAlive || cancel.isAlive
            if(cancelUnsupported) {
                File(dir,"cancel-unsupported.csv").writeText("code,player_alive,producer_alive\n4,${if(player!!.isAlive)1 else 0},${if(producer!!.isAlive)1 else 0}\n")
                // Keep exclusive lease until the native worker actually exits. No next probe.
            } else { seal();LocalAudioProbeActivity.lease.release() }
            done()
        },"local-audio-deadline").start()
    }
    private fun play() {
        val epoch=AudioPlaybackEpoch();var sourceAnchor=-1L;var localAnchor=-1L
        try {
            minBuffer=AudioTrack.getMinBufferSize(AudioPcm.RATE,AudioFormat.CHANNEL_OUT_STEREO,AudioFormat.ENCODING_PCM_16BIT)
            check(minBuffer>0 && minBuffer<=AudioPcm.FRAME_BYTES*8)
            val t=AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(AudioPcm.RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                .setBufferSizeInBytes(maxOf(minBuffer,AudioPcm.FRAME_BYTES*2)).setTransferMode(AudioTrack.MODE_STREAM).build()
            synchronized(lifecycleLock) { track.set(t) };check(t.state==AudioTrack.STATE_INITIALIZED);buffer=t.bufferSizeInFrames;startupUnderruns=t.underrunCount
            if(variant.immediate && !stop.get()) { t.play();playNs=System.nanoTime();epoch.transition() }
            val ts=AudioTimestamp()
            while(!stop.get() && System.nanoTime()<cutoff) {
                val pollBegin=System.nanoTime();val item=queue.poll(100,TimeUnit.MILLISECONDS)
                if(item==null) { if(emptyPollCount<128) { val o=emptyPollCount++*4;emptyPolls[o]=pollBegin;emptyPolls[o+1]=System.nanoTime();emptyPolls[o+2]=t.playbackHeadPosition.toLong() and 0xffffffffL;emptyPolls[o+3]=t.underrunCount.toLong() } else emptyPollLoss++;continue }
                val now=System.nanoTime();val r=playRows[item.index];r[0]=1;r[1]=item.index.toLong();r[2]=pollBegin;r[3]=now;r[4]=item.emit;r[5]=item.receipt;r[6]=queue.size.toLong();r[7]=now-item.receipt
                var offset=0
                localAudioObservation({
                if(firstPcm==0L) { firstPcm=now;firstPcmUnderruns=t.underrunCount }
                if(now-item.receipt>=AudioPcm.MAX_AGE_NS) { stale.incrementAndGet();r[8]=1;return@localAudioObservation }
                if(sourceAnchor<0) { sourceAnchor=item.emit;localAnchor=item.receipt }
                val error=AudioPcm.relativeError(item.emit,sourceAnchor,item.receipt,localAnchor);r[9]=error
                val action=AudioAnchorPolicy.decide(error);r[10]=action.ordinal.toLong()
                if(action!=AudioAnchorPolicy.Action.PASS) { sourceAnchor=item.emit;localAnchor=item.receipt }
                if(action==AudioAnchorPolicy.Action.RESET_LATE) {
                    stale.incrementAndGet();t.pause();epoch.transition();t.flush();epoch.transition(true);t.play();epoch.transition();r[8]=2;r[13]=epoch.epoch;r[14]=epoch.epochSubmitted;r[23]=epoch.resets;r[24]=epoch.lifetimeSubmitted;return@localAudioObservation
                }
                if(playNs==0L && !stop.get()) { t.play();playNs=System.nanoTime();epoch.transition() }
                var attempts=0;val deadline=now+AudioPcm.MAX_AGE_NS
                while(offset<item.pcm.size && !stop.get()) {
                    if(attempts>=LocalAudioPolicy.ATTEMPTS)writeLoss.incrementAndGet()
                    check(attempts<LocalAudioPolicy.ATTEMPTS) { "TRACE_CAP" }
                    val begin=System.nanoTime();inWrite.set(begin)
                    val n=try { t.write(item.pcm,offset,item.pcm.size-offset,if(variant.blocking)AudioTrack.WRITE_BLOCKING else AudioTrack.WRITE_NON_BLOCKING) } finally { inWrite.set(0) }
                    val end=System.nanoTime();val o=26+attempts*5;r[o]=begin;r[o+1]=end;r[o+2]=n.toLong();r[o+3]=offset.toLong();r[o+4]=if(variant.blocking)0 else 1
                    attempts++;r[11]=attempts.toLong();writes.incrementAndGet()
                    offset=LocalAudioPolicy.advance(offset,n,item.pcm.size);if(n>0)epoch.submit((n/4).toLong())
                    if(n==0) { check(!variant.blocking && System.nanoTime()<deadline);Thread.sleep(2) }
                }
                }, {
                r[12]=offset.toLong();r[13]=epoch.epoch;r[14]=epoch.epochSubmitted;r[15]=epoch.head(t.playbackHeadPosition);r[16]=epoch.queued(r[15]);r[17]=t.underrunCount.toLong()
                val valid=t.getTimestamp(ts);r[18]=if(valid)1 else 0;r[19]=if(valid)ts.framePosition else -1;r[20]=if(valid)ts.nanoTime else -1;r[21]=(t.routedDevice?.type ?: -1).toLong();r[22]=stale.get();r[23]=epoch.resets;r[24]=epoch.lifetimeSubmitted;r[25]=System.nanoTime()
                })
            }
        } catch(e: InterruptedException) { if(!stop.get())failure.compareAndSet(0,5) }
        catch(e: Exception) { failure.compareAndSet(0,5) }
        finally {
            stop();Thread.interrupted()
            synchronized(lifecycleLock) {
            track.getAndSet(null)?.let { t ->
                cleanup[0]=System.nanoTime();cleanup[1]=epoch.epoch;cleanup[2]=epoch.lifetimeSubmitted;cleanup[3]=epoch.epochSubmitted;cleanup[4]=epoch.resets
                cleanup[5]=if(runCatching { t.stop();epoch.transition() }.isSuccess)1 else 0;cleanup[6]=System.nanoTime();cleanup[7]=epoch.epoch
                cleanup[8]=if(runCatching { t.flush();epoch.transition(true) }.isSuccess)1 else 0;cleanup[9]=System.nanoTime();cleanup[10]=epoch.epoch;cleanup[11]=epoch.resets;cleanup[12]=epoch.epochSubmitted
                released=runCatching { t.release() }.isSuccess;cleanup[13]=if(released)1 else 0;cleanup[14]=System.nanoTime()
            }
            }
            endNs=System.nanoTime()
        }
    }
    private fun seal() {
        try {
            File(dir,"emit.csv").bufferedWriter().use { out -> out.write("present,index,due_ns,emit_ns,receipt_ns,queue_size,queue_drop,end_ns,skipped\n");emitRows.forEach { out.write(it.joinToString(",")+"\n") } }
            File(dir,"player.jsonl").bufferedWriter().use { out -> playRows.filter { it[0]==1L }.forEach { r -> out.write(r.take(26).joinToString(",","{\"values\":[", "],\"writes\":["));out.write((0 until r[11].toInt()).joinToString(",") { i -> r.slice(26+i*5 until 31+i*5).joinToString(",","[","]") });out.write("]}\n") } }
            File(dir,"cleanup.csv").writeText("begin_ns,epoch,lifetime_submitted,epoch_submitted,resets,stop_ok,stop_end_ns,stop_epoch,flush_ok,flush_end_ns,flush_epoch,flush_resets,flush_submitted,release_ok,release_end_ns\n"+cleanup.joinToString(",")+"\n")
            File(dir,"empty-polls.json").writeText((0 until emptyPollCount).joinToString(",","[","]\n") { i -> emptyPolls.slice(i*4 until i*4+4).joinToString(",","[","]") })
            File(dir,"startup.csv").writeText("initial_underruns,first_pcm_underruns,empty_poll_loss\n$startupUnderruns,$firstPcmUnderruns,$emptyPollLoss\n")
            File(dir,"result.csv").writeText("schema,reason,released,producer_joined,player_joined,origin_ns,first_due_ns,cutoff_ns,first_pcm_ns,play_ns,end_ns,min_bytes,buffer_frames,queue_drop,stale,writes,write_loss\n1,${failure.get()},${if(released)1 else 0},1,1,$origin,$first,$cutoff,$firstPcm,$playNs,$endNs,$minBuffer,$buffer,${drops.get()},${stale.get()},${writes.get()},${writeLoss.get()}\n")
        } catch(e: Exception) { File(dir,"seal-failed.csv").writeText("code\n6\n") }
    }
}
