package dev.tvlink.receiver

import android.app.ActivityManager
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import dev.tvlink.protocol.ProbeMedia
import java.io.BufferedInputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport

/** Independent original-PTS local diagnostic. This entry never invokes LocalReplayRun/execute. */
class DecoderDrainActivity : ComponentActivity(), SurfaceHolder.Callback {
    private val current=AtomicBoolean(true)
    private val reason=AtomicInteger(0)
    private val main=Handler(Looper.getMainLooper())
    private var worker: Thread?=null
    @Volatile private var inputWorker: Thread?=null
    private var directory: File?=null
    private var variant: DrainVariant?=null
    private var launched=false
    private fun cancel() { current.set(false);reason.compareAndSet(0,2);inputWorker?.interrupt() }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        // Refuse any existing product/other diagnostic task rather than stopping it.
        val idle=runCatching {
            getSystemService(ActivityManager::class.java).appTasks.all { task ->
                val i=task.taskInfo
                listOfNotNull(i.baseActivity,i.topActivity).all {
                    it.className in setOf(PairActivity::class.java.name,DecoderDrainActivity::class.java.name)
                }
            }
        }.getOrDefault(false)
        val token=intent.getStringExtra("token")
        val base=File(filesDir,"decoder-drain/runs")
        variant=if(BuildConfig.DEBUG && state==null && idle) lease.claim(base,token,intent.getStringExtra("variant")) else null
        if(variant==null) { finish();return }
        directory=File(base,checkNotNull(token))
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val view=SurfaceView(this);view.holder.setFixedSize(1920,1080);view.holder.addCallback(this)
        val box=android.widget.FrameLayout(this).apply { setBackgroundColor(android.graphics.Color.BLACK);addView(view) }
        box.addOnLayoutChangeListener { _,l,t,r,b,_,_,_,_ ->
            val w=minOf(r-l,(b-t)*16/9);val h=w*9/16
            if(w>0 && h>0 && (view.layoutParams.width!=w || view.layoutParams.height!=h))
                view.layoutParams=android.widget.FrameLayout.LayoutParams(w,h,android.view.Gravity.CENTER)
        }
        setContentView(box)
    }
    override fun surfaceCreated(holder: SurfaceHolder) {}
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if(launched) { cancel();return }
        if(width!=1920 || height!=1080 || !holder.surface.isValid) { cancel();finish();return }
        launched=true
        worker=Thread({ execute(holder.surface) },"tvlink-drain-lifecycle").apply { start() }
    }
    override fun surfaceDestroyed(holder: SurfaceHolder) { cancel() }
    override fun onStop() { cancel();if(!launched && variant!=null) lease.release(true);super.onStop() }
    private fun input()=BufferedInputStream(assets.open(LocalReplayFixture.ASSET),65536)
    private fun execute(surface: android.view.Surface) {
        val dir=checkNotNull(directory);val v=checkNotNull(variant)
        var decoder: DrainDecoder?=null;var timeline: DecoderTimeline?=null
        var origin=0L;var submitted=0;var safe=false;var inputJoinFailed=false
        val outputs=AtomicInteger();val callbackErrors=AtomicInteger()
        val ids=LongArray(3597);val pts=LongArray(3597);val counts=IntArray(3597)
        fun active()=current.get() && reason.get()==0 && surface.isValid
        fun fail() { reason.compareAndSet(0,4);current.set(false);inputWorker?.interrupt() }
        fun idFor(p: Long): Long { val i=java.util.Arrays.binarySearch(pts,p);return if(i>=0) ids[i] else 0 }
        try {
            check(active());check(LocalReplayFixture.validate(::input)==3597)
            LocalReplayFixture(input()).use { f ->
                check(f.request==REQUEST);var i=0
                while(true) { val a=f.next() ?: break;ids[i]=a.frame.id;pts[i]=a.originalPtsUs;check(a.frame.ptsUs==a.originalPtsUs);i++ }
                check(i==3597)
            }
            check(active())
            val t=checkNotNull(DecoderTimeline.open(dir,"0",REQUEST));timeline=t
            t.display(this,SurfaceGeometry(1,1920,1080),surface.isValid)
            val render: (Long,Long)->Unit={ p,_ ->
                val i=java.util.Arrays.binarySearch(pts,p)
                // Callback handler is the only writer; read only after decoder release joins it.
                if(i<0) callbackErrors.incrementAndGet() else { counts[i]++;if(counts[i]>1 || !active()) callbackErrors.incrementAndGet() }
            }
            LocalReplayFixture(input()).use { f ->
                val mf=MediaFormat.createVideoFormat("video/avc",ProbeMedia.WIDTH,ProbeMedia.HEIGHT).apply {
                    setInteger(MediaFormat.KEY_FRAME_RATE,ProbeMedia.FPS)
                    setByteBuffer("csd-0",ByteBuffer.wrap(f.csd[0]));setByteBuffer("csd-1",ByteBuffer.wrap(f.csd[1]))
                }
                if(v==DrainVariant.async_original) {
                    val a=AsyncDecoder(REQUEST,::active,{}, { fail() },t,finishTimeline=false,outputReleased={ outputs.incrementAndGet() })
                    decoder=object : DrainDecoder {
                        override fun submit(frame: ProbeMedia.Frame,trace: ReceiverTrace,begin: Long)=a.submit(frame,trace,begin)
                        override fun release()=a.release()
                    }
                    a.start("OMX.amlogic.avc.decoder.awesome",mf,surface,render)
                } else {
                    val s=SyncDrainDecoder(::active,t,::idFor,::fail,{ outputs.incrementAndGet() },render)
                    decoder=s;s.start(mf,surface)
                }
                check(active());origin=System.nanoTime()
                File(dir,"variant.txt").writeText(v.name+"\n")
                File(dir,"config.csv").writeText("schema,request,width,height,fps,release_boolean,origin_ns,pts_mode\n1,$REQUEST,1920,1080,60,1,$origin,0\n")
                val inputFailure=java.util.concurrent.atomic.AtomicReference<Exception?>()
                val feeder=Thread({
                  try {
                    File(dir,"feed.csv").bufferedWriter(Charsets.US_ASCII,65536).use { out ->
                    out.write("orig_au,orig_pts_us,codec_pts_us,flags,scheduled_due_ns,actual_submit_begin_ns,actual_submit_end_ns,lateness_ns,outcome\n")
                    val trace=ReceiverTrace { _,_-> }
                    while(true) {
                        val a=f.next() ?: break
                        val due=Math.addExact(origin,a.relativeDueNs)
                        while(active() && System.nanoTime()<due) {
                            LockSupport.parkNanos(minOf(due-System.nanoTime(),5_000_000L).coerceAtLeast(1))
                            if(Thread.interrupted()) throw InterruptedException()
                        }
                        val begin=System.nanoTime();var queued=false;var outcome=-1
                        try {
                            if(active() && begin-due<100_000_000L) {
                                t.receiver.row(DecoderTimeline.RX,begin,a.frame.id,a.frame.ptsUs)
                                queued=checkNotNull(decoder).submit(a.frame,trace,begin);outcome=if(queued) 1 else 0
                            } else outcome=-2
                        } finally {
                            val end=System.nanoTime()
                            out.write("${a.frame.id},${a.originalPtsUs},${a.frame.ptsUs},${a.flags},$due,$begin,$end,${(begin-due).coerceAtLeast(0)},$outcome\n")
                            if(queued) submitted++
                            if(!DecoderDrainPolicy.valid(due,begin,end,queued)) { reason.compareAndSet(0,5);current.set(false) }
                        }
                        check(active())
                    }
                }
                  } catch(e: Exception) { inputFailure.set(e);current.set(false);reason.compareAndSet(0,5) }
                },"tvlink-drain-input")
                inputWorker=feeder;feeder.start()
                val feedDeadline=origin+62_500_000_000L
                while(feeder.isAlive && active() && System.nanoTime()<feedDeadline) feeder.join(10)
                if(feeder.isAlive) { current.set(false);feeder.interrupt() }
                if(!DecoderDrainPolicy.join(listOf(feeder))) { inputJoinFailed=true;throw IllegalStateException("Input worker unavailable") }
                inputFailure.get()?.let { throw it }
                check(active())
                val until=System.nanoTime()+DecoderDrainPolicy.DRAIN_NS
                while(active() && System.nanoTime()<until) {
                    LockSupport.parkNanos(5_000_000L);if(Thread.interrupted()) throw InterruptedException()
                }
                check(active());reason.compareAndSet(0,1)
            }
        } catch(_: Exception) { reason.compareAndSet(0,4) }
        finally {
            current.set(false);Thread.interrupted()
            inputWorker?.interrupt()
            val inputJoined=!inputJoinFailed && runCatching { DecoderDrainPolicy.join(listOfNotNull(inputWorker)) }.getOrDefault(false)
            safe=inputJoined && runCatching { decoder?.release() ?: true }.getOrDefault(false)
            if(!safe) reason.set(7) // unavailable; no cross-thread release and lease stays occupied
            val t=timeline
            if(safe) {
                t?.control?.row(DecoderTimeline.STOP,System.nanoTime(),REQUEST,a=reason.get().toLong(),b=1)
                t?.finish()
                val end=System.nanoTime()+1_000_000_000L
                while(t!=null && !File(dir,"timing.v2.bin").isFile && System.nanoTime()<end) LockSupport.parkNanos(1_000_000L)
                if(t!=null && !File(dir,"timing.v2.bin").isFile) reason.set(6)
                File(dir,"callback-counts.csv").bufferedWriter().use { out ->
                    out.write("orig_au,orig_pts_us,codec_pts_us,software_callbacks\n")
                    for(i in ids.indices) out.write("${ids[i]},${pts[i]},${pts[i]},${counts[i]}\n")
                }
            }
            runCatching {
                File(dir,"terminal.csv").writeText("reason,submitted,outputs,release_ok,finish_ns,origin_ns,callback_errors\n${reason.get()},$submitted,${outputs.get()},${if(safe) 1 else 0},${System.nanoTime()},$origin,${callbackErrors.get()}\n")
            }
            lease.release(safe);main.post { if(!isFinishing) finish() }
        }
    }
    companion object { private val lease=DecoderDrainLease();private const val REQUEST=2492782223314978015L }
}
