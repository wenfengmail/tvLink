package dev.tvlink.receiver

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import dev.tvlink.protocol.ProbeMedia
import java.util.concurrent.atomic.AtomicBoolean

internal interface DrainDecoder {
    fun submit(frame: ProbeMedia.Frame, trace: ReceiverTrace, begin: Long): Boolean
    fun release(): Boolean
}

/** submit is exclusively called by the feeding worker; output indexes have a different sole owner. */
internal class SyncDrainDecoder(
    private val current: () -> Boolean,
    private val timeline: DecoderTimeline,
    private val idForPts: (Long) -> Long,
    private val onFailure: () -> Unit,
    private val outputReleased: () -> Unit,
    private val rendered: (Long, Long) -> Unit,
) : DrainDecoder {
    private val stopping = AtomicBoolean()
    private val callbacks = HandlerThread("tvlink-drain-render").apply { start() }
    private val handler = Handler(callbacks.looper)
    private var codec: MediaCodec? = null
    private var output: Thread? = null
    private val renderCounts = HashMap<Long,Long>() // callback thread only, bounded by fixture identities
    fun start(format: MediaFormat, surface: Surface) {
        val d = MediaCodec.createByCodecName("OMX.amlogic.avc.decoder.awesome").also { codec=it }
        d.configure(format,surface,null,0)
        d.setOnFrameRenderedListener({ _, pts, ns ->
            val id=idForPts(pts)
            val count=(renderCounts[pts] ?: 0)+1
            if (renderCounts.size < 8192 || renderCounts.containsKey(pts)) renderCounts[pts]=count
            val state=if(stopping.get()) 1L else if(current()) 0L else 2L
            timeline.control.row(DecoderTimeline.RENDERED,System.nanoTime(),id,pts,ns,count,state)
            rendered(pts,ns)
        },handler)
        d.start()
        output=Thread({
            try {
                val info=MediaCodec.BufferInfo()
                while(!stopping.get()) {
                    val index=d.dequeueOutputBuffer(info,DecoderDrainPolicy.POLL_US)
                    if(index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val f=d.outputFormat
                        timeline.owner.row(DecoderTimeline.FORMAT,System.nanoTime(),a=f.getInteger(MediaFormat.KEY_WIDTH).toLong(),b=f.getInteger(MediaFormat.KEY_HEIGHT).toLong())
                    }
                    if(index < 0) continue
                    val pts=info.presentationTimeUs; val id=idForPts(pts)
                    timeline.owner.row(DecoderTimeline.OUTPUT_CALLBACK,System.nanoTime(),id,pts,index.toLong(),info.size.toLong(),info.flags.toLong(),if(stopping.get()) 1 else 0)
                    val use=!stopping.get() && current() && info.size>0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                    timeline.owner.row(DecoderTimeline.RELEASE_BEGIN,System.nanoTime(),id,pts,index.toLong(),if(use) 1 else 0)
                    val begin=System.nanoTime(); var ok=false
                    try { d.releaseOutputBuffer(index,use);ok=true }
                    finally { timeline.owner.row(DecoderTimeline.RELEASE_END,System.nanoTime(),id,pts,index.toLong(),if(ok) 1 else 0,begin,if(use) 1 else 0) }
                    if(use) outputReleased()
                }
            } catch(_: Exception) { if(!stopping.get()) onFailure() }
        },"tvlink-drain-output").apply { start() }
    }
    override fun submit(frame: ProbeMedia.Frame, trace: ReceiverTrace, begin: Long): Boolean {
        val d=checkNotNull(codec); val deadline=begin+DecoderDrainPolicy.INPUT_NS
        var index=-1
        while(!stopping.get() && current() && System.nanoTime()<deadline && index<0) {
            val remaining=(deadline-System.nanoTime()).coerceAtLeast(0)/1000
            index=d.dequeueInputBuffer(minOf(DecoderDrainPolicy.POLL_US,remaining))
        }
        if(index<0 || !current() || stopping.get()) return false
        val buffer=checkNotNull(d.getInputBuffer(index));buffer.clear();check(buffer.remaining()>=frame.size)
        frame.copyTo(buffer)
        timeline.receiver.row(DecoderTimeline.QUEUE_BEGIN,System.nanoTime(),frame.id,frame.ptsUs,index.toLong(),frame.size.toLong())
        val start=System.nanoTime();var ok=false
        try {
            if(current() && !stopping.get() && start<deadline) { d.queueInputBuffer(index,0,frame.size,frame.ptsUs,0);ok=true }
        } finally { timeline.receiver.row(DecoderTimeline.QUEUE_END,System.nanoTime(),frame.id,frame.ptsUs,index.toLong(),if(ok) 1 else 0,start) }
        return ok
    }
    override fun release(): Boolean {
        // Called only after the feeding worker has stopped and joined. No input remains in flight.
        stopping.set(true)
        val deadline=System.nanoTime()+2_000_000_000L
        if(!DecoderDrainPolicy.join(listOfNotNull(output), (deadline-System.nanoTime()).coerceAtLeast(0))) return false
        codec?.setOnFrameRenderedListener(null,null)
        callbacks.quitSafely()
        if(!DecoderDrainPolicy.join(listOf(callbacks), (deadline-System.nanoTime()).coerceAtLeast(0))) return false
        if(System.nanoTime()>=deadline) return false
        val releaseOk=AtomicBoolean()
        val releaser=Thread({
            try { codec?.release();codec=null;releaseOk.set(true) }
            catch(_: Exception) { }
            finally { timeline.owner.row(DecoderTimeline.OWNER_RELEASE_END,System.nanoTime(),a=if(releaseOk.get()) 1 else 0) }
        },"tvlink-drain-release").apply { start() }
        return DecoderDrainPolicy.join(listOf(releaser),(deadline-System.nanoTime()).coerceAtLeast(0)) && releaseOk.get()
    }
}
