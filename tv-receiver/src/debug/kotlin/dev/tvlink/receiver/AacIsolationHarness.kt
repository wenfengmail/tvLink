package dev.tvlink.receiver

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import dev.tvlink.diagnostics.AacCodecOwner
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class AacIsolationHarness(private val directory: File,private val aus: List<ByteArray>,private val lease: AacIsolationLease,private val finished: ()->Unit) {
    private val cancelled=AtomicBoolean()
    private val started=AtomicBoolean()
    private var creationCleanupFailed=false
    private val signal=CountDownLatch(1)
    private val rows=ArrayList<String>(10000)
    private var loss=0L
    @Volatile private var cancelNs=0L
    @Volatile private var cleanupBegin=0L
    @Volatile private var cleanupOk=false
    @Volatile private var terminal="unverified"
    private var codecName="unselected"
    private var empty=0L
    private var outputCount=0
    private val pending=AacIsolationPending()
    private val owner=Thread({ runOwner() },"tvlink-aac-isolation-owner")
    private fun emit(kind: String,vararg values: Long) { synchronized(rows) { if(rows.size<10000)rows.add(kind+","+values.joinToString(",")) else loss++ } }
    fun start() {
        if(!started.compareAndSet(false,true))return
        owner.start()
        Thread({
            signal.await(11,TimeUnit.SECONDS)
            if(owner.isAlive && !cancelled.get() && cleanupBegin==0L)cancel()
            val origin=listOf(cancelNs,cleanupBegin).filter {it!=0L}.minOrNull() ?: System.nanoTime()
            val budget=AacIsolationCleanup.remaining(origin,System.nanoTime())
            if(budget>0)owner.join(budget/1_000_000,budget.rem(1_000_000).toInt())
            val ack=System.nanoTime();val elapsed=ack-origin
            val ok=AacIsolationCleanup.acknowledged(origin,ack,owner.isAlive,cleanupOk)
            lease.acknowledge(ok,elapsed)
            emit("cleanup_ack",origin,ack,if(ok)1 else 0,if(owner.isAlive)1 else 0)
            val snapshot=synchronized(rows) { rows.toList() }
            try {
                check(directory.mkdirs());File(directory,"records.csv").writeText(snapshot.joinToString("\n",postfix="\n"))
                File(directory,"terminal.json").writeText(org.json.JSONObject().put("schema",1).put("status",if(!ok)"blocked" else terminal).put("codec",codecName).put("loss",loss).put("records",snapshot.size).put("empty_dequeues",empty).put("outputs",outputCount).put("submitted",pending.submitted).put("tail_pending",pending.entries.size).put("eos",false).put("cleanup_ok",ok).put("cleanup_ns",elapsed).put("owner_alive",owner.isAlive).toString(2))
            } catch(e: Exception) { /* Missing footer is an invalid measurement; never synthesize success. */ }
            finished()
        },"tvlink-aac-isolation-supervisor").start()
    }
    fun cancel() { if(started.get() && !owner.isAlive)return; if(cancelled.compareAndSet(false,true)) {cancelNs=System.nanoTime();emit("cancel",cancelNs);signal.countDown();owner.interrupt();start()} }
    private fun create(): MediaCodec {
        val format=MediaFormat.createAudioFormat("audio/mp4a-latm",48000,2)
        format.setInteger(MediaFormat.KEY_AAC_PROFILE,MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        format.setByteBuffer("csd-0",ByteBuffer.wrap(byteArrayOf(0x11,0x90.toByte())))
        val candidates=MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder && it.supportedTypes.any { t->t.equals("audio/mp4a-latm",true) } }.sortedBy { if(Build.VERSION.SDK_INT>=29)it.isSoftwareOnly else it.name.startsWith("OMX.google.") || it.name.startsWith("c2.android.") }
        var failure: Exception?=null
        for(candidate in candidates) {
            check(!cancelled.get()) {"CANCELLED_BEFORE_CODEC"}
            val createBegin=System.nanoTime()
            var c: MediaCodec?=null
            try {
                if(!candidate.getCapabilitiesForType("audio/mp4a-latm").isFormatSupported(format))continue
                c=MediaCodec.createByCodecName(candidate.name);c.configure(format,null,null,0);c.start();codecName=c.name
                emit("codec",System.nanoTime(),c.name.hashCode().toLong(),if(Build.VERSION.SDK_INT<29)0 else if(c.codecInfo.isSoftwareOnly)1 else if(c.codecInfo.isHardwareAccelerated)2 else 3)
                emit("create",createBegin,System.nanoTime(),1);return c
            } catch(e: Exception) {failure=e;emit("create",createBegin,System.nanoTime(),0);if(!runCatching {c?.release()}.isSuccess)creationCleanupFailed=true }
        }
        throw IllegalStateException("UNSUPPORTED_AAC_CODEC",failure)
    }
    private fun runOwner() {
        var codec: MediaCodec?=null
        try {
            check(!cancelled.get()) {"CANCELLED_BEFORE_CODEC"}
            val c=create();codec=c
            val info=MediaCodec.BufferInfo();var formatSeen=false;var seq=0
            val start=System.nanoTime();val cutoff=start+AacIsolationPolicy.DURATION
            emit("source",start,cutoff,AacIsolationPolicy.SLOTS.toLong(),aus.size.toLong())
            fun drain(): Boolean {
                val begin=System.nanoTime();val index=c.dequeueOutputBuffer(info,0);val end=System.nanoTime()
                if(index!=MediaCodec.INFO_TRY_AGAIN_LATER || empty++%64==0L)emit("dequeue",begin,end,index.toLong(),if(index>=0)info.presentationTimeUs else -1,if(index>=0)info.size.toLong() else -1,pending.entries.size.toLong(),pending.submitted.toLong())
                if(index==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f=c.outputFormat;AacCodecOwner.observeFormat(f,3) {kind,values->emit(kind,*values)};AacCodecOwner.verifyDecoded(f);formatSeen=true;return true
                }
                if(index<0) {check(index==MediaCodec.INFO_TRY_AGAIN_LATER || index==MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {"UNSUPPORTED_DEQUEUE"};return index==MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED}
                try {
                    emit("raw_output",end,info.presentationTimeUs,info.size.toLong(),info.flags.toLong(),pending.entries.size.toLong(),pending.submitted.toLong())
                    check(formatSeen && info.size in 1..8192 && info.size%4==0 && info.flags==0) {"UNSUPPORTED_PCM"}
                    val count=pending.entries.size
                    val (input,later)=pending.output(info.presentationTimeUs,end)
                    emit("output",end,input.seq.toLong(),info.presentationTimeUs,input.admitted,input.begin,input.end,count.toLong(),pending.submitted.toLong(),later.toLong(),end-input.end,end-input.admitted)
                    outputCount++
                } finally {
                    val release=System.nanoTime();c.releaseOutputBuffer(index,false);emit("release",release,System.nanoTime(),info.presentationTimeUs)
                };return true
            }
            while(!cancelled.get()) {
                var now=System.nanoTime();pending.checkAge(now)
                while(!cancelled.get() && drain()) {pending.checkAge(System.nanoTime())}
                now=System.nanoTime()
                if(now>=cutoff) {
                    check(seq==AacIsolationPolicy.SLOTS) {"SOURCE_MISSING"}
                    if(pending.entries.isEmpty()) {terminal="success_diagnostic_only";break}
                    check(now<cutoff+AacIsolationPolicy.AGE) {"TAIL_MISSING"}
                    Thread.sleep(1);continue
                }
                if(seq>=AacIsolationPolicy.SLOTS || now<AacIsolationPolicy.due(start,seq)) {Thread.sleep(1);continue}
                if(AacIsolationPolicy.missed(start,seq,now)) {emit("source_skip",now,seq.toLong());error("SOURCE_SLOT_GAP")}
                val admitted=now;pending.admit(admitted);val pts=AacIsolationPolicy.pts(seq)
                emit("admission",admitted,seq.toLong(),pts,seq.toLong()*1024,pending.entries.size.toLong())
                var submitted=false
                while(!cancelled.get() && !submitted) {
                    val begin=System.nanoTime();check(begin-admitted<AacIsolationPolicy.AGE) {"INPUT_AGE"}
                    check(begin<AacIsolationPolicy.due(start,seq+1)) {"SOURCE_INPUT_LATE"}
                    val index=c.dequeueInputBuffer(0)
                    if(index>=0) {
                        val b=checkNotNull(c.getInputBuffer(index));b.clear();check(b.remaining()>=aus[seq].size);b.put(aus[seq]);c.queueInputBuffer(index,0,aus[seq].size,pts,0)
                    }
                    val end=System.nanoTime();emit("input",begin,end,seq.toLong(),pts,seq.toLong()*1024,index.toLong(),admitted,pending.entries.size.toLong(),if(index>=0)1 else 0)
                    if(index>=0) {pending.add(AacIsolationPending.Input(seq,admitted,begin,end));seq++;submitted=true;check(end<AacIsolationPolicy.due(start,seq)) {"SOURCE_INPUT_LATE"}}
                    else {drain();Thread.sleep(1)}
                }
            }
            if(cancelled.get())terminal="cancelled"
        } catch(e: Exception) {
            terminal=if(cancelled.get())"cancelled" else "failed"
            emit("failure",System.nanoTime(),e.javaClass.name.hashCode().toLong(),(e.message ?: "").hashCode().toLong())
            synchronized(rows) {if(rows.size<10000)rows.add("reason,"+(e.message ?: e.javaClass.simpleName).replace(',','_').replace('\n',' ')) else loss++}
        } finally {
            cleanupBegin=System.nanoTime();emit("cleanup_begin",cleanupBegin);signal.countDown();Thread.interrupted()
            var ok=!creationCleanupFailed
            codec?.let { c->val begin=System.nanoTime();try {c.stop()} catch(e: Exception) {ok=false};emit("stop",begin,System.nanoTime());val release=System.nanoTime();try {c.release()} catch(e: Exception) {ok=false};emit("codec_release",release,System.nanoTime()) }
            aus.forEach {it.fill(0)};cleanupOk=ok;emit("owner_end",System.nanoTime(),if(ok)1 else 0)
        }
    }
}
