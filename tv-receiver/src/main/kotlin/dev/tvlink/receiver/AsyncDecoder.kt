package dev.tvlink.receiver

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import dev.tvlink.protocol.ProbeMedia
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Codec callbacks, output release and destruction all run on the codec owner thread. */
internal class AsyncDecoder(
    private val request: Long,
    private val current: () -> Boolean,
    private val emit: (String) -> Unit,
    private val onFailure: (Exception) -> Unit,
    private val timeline: DecoderTimeline? = null,
    private val finishTimeline: Boolean = true,
    private val outputReleased: () -> Unit = {},
) {
    class Pending(val frame: ProbeMedia.Frame, val startNs: Long) {
        val done = CountDownLatch(1)
        @Volatile var queued = false
        var waitNs = -1L
        var copyNs = -1L
        var queueNs = -1L
    }

    private val slots = ArrayDeque<Int>() // indexes lent by MediaCodec, not a media queue
    private val handoff = CodecHandoff<Pending>()
    private val thread = object : HandlerThread("tvlink-decoder") {
        override fun run() {
            try { super.run() } finally { if (finishTimeline) timeline?.finish() }
        }
    }.apply { start() }
    val handler = Handler(thread.looper)
    private val closing = AtomicBoolean()
    private val released = CountDownLatch(1)
    private var codec: MediaCodec? = null
    private var submitted = 0L
    private var lastOutputLog = 0L
    private var maxOutputReleaseNs = 0L
    @Volatile private var releaseOk = false

    fun start(name: String, format: MediaFormat, surface: Surface, rendered: (Long, Long) -> Unit) {
        val done = CountDownLatch(1)
        val failure = AtomicReference<Exception?>()
        check(handler.post {
            try {
                val d = MediaCodec.createByCodecName(name).also { codec = it }
                d.setCallback(callback, handler)
                d.configure(format, surface, null, 0)
                if (DecoderLowLatency.parameters(name, android.os.Build.VERSION.SDK_INT).isNotEmpty()) {
                    emit(DecoderLowLatency.observe {
                        val actual = d.inputFormat
                        val read: (String) -> Int? = { key -> if (actual.containsKey(key)) actual.getInteger(key) else null }
                        read
                    })
                }
                d.setOnFrameRenderedListener({ _, pts, ns ->
                    timeline?.let {
                        val arrival = System.nanoTime()
                        val state = disposition()
                        val id = it.map.find(request, pts, rendered = true)
                        it.owner.row(DecoderTimeline.RENDERED, arrival, id, pts, ns, it.map.renderedCount(id), state)
                    }
                    if (!closing.get() && current()) rendered(pts, ns)
                }, handler)
                d.start()
            } catch (e: Exception) { failure.set(e) } finally { done.countDown() }
        })
        check(done.await(4, TimeUnit.SECONDS)) { "Decoder startup did not exit" }
        failure.get()?.let { throw it }
    }

    fun submit(frame: ProbeMedia.Frame, trace: ReceiverTrace, receivedNs: Long = System.nanoTime()): Boolean {
        val pending = Pending(frame, receivedNs)
        val deadline = pending.startNs + INPUT_LIMIT_NS
        val ticket = handoff.offer(request, pending, deadline)
        timeline?.receiver?.row(DecoderTimeline.OFFER, pending.startNs, frame.id, frame.ptsUs, deadline, if (ticket != null) 1 else 0)
        if (ticket == null) return false
        if (timeline == null) check(handler.post { pumpSafely() })
        else {
            val id = frame.id
            val pts = frame.ptsUs
            check(handler.post {
                timeline.owner.row(DecoderTimeline.OWNER_WAKE, System.nanoTime(), id, pts, slots.size.toLong(), disposition())
                pumpSafely()
            })
        }
        val finished = pending.done.await((ticket.deadlineNs - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
        trace.inputNs = if (finished) pending.waitNs else System.nanoTime() - pending.startNs
        if (finished) {
            trace.copyNs = pending.copyNs
            trace.queueNs = pending.queueNs
        }
        val queued = finished && pending.queued
        timeline?.receiver?.row(DecoderTimeline.SUBMIT_END, System.nanoTime(), frame.id, frame.ptsUs,
            if (finished) 1 else 0, if (queued) 1 else 0, trace.inputNs)
        return queued
    }

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
            val stopped = closing.get()
            timeline?.owner?.row(DecoderTimeline.INPUT_CALLBACK, System.nanoTime(), a = index.toLong(),
                b = slots.size.toLong(), c = disposition(stopped))
            if (stopped) return
            slots.addLast(index)
            pumpSafely()
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            val stopped = closing.get()
            if (stopped && timeline == null) return
            val arrival = if (timeline != null) System.nanoTime() else 0L
            val pts = info.presentationTimeUs
            val id = timeline?.map?.find(request, pts) ?: 0L
            timeline?.owner?.row(DecoderTimeline.OUTPUT_CALLBACK, arrival, id, pts, index.toLong(),
                info.size.toLong(), info.flags.toLong(), disposition(stopped))
            if (stopped) return
            try {
                val use = current() && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                timeline?.owner?.row(DecoderTimeline.RELEASE_BEGIN, System.nanoTime(), id, pts, index.toLong(), if (use) 1 else 0)
                val start = System.nanoTime()
                val ns = if (timeline == null) {
                    codec.releaseOutputBuffer(index, use)
                    System.nanoTime() - start
                } else {
                    var end = 0L
                    var ok = false
                    try {
                        codec.releaseOutputBuffer(index, use)
                        end = System.nanoTime()
                        ok = true
                    } finally {
                        timeline.owner.row(DecoderTimeline.RELEASE_END, if (ok) end else System.nanoTime(), id, pts,
                            index.toLong(), if (ok) 1 else 0, start, if (use) 1 else 0)
                    }
                    end - start
                }
                if (use) {
                    outputReleased()
                    submitted++
                    maxOutputReleaseNs = maxOf(maxOutputReleaseNs, ns)
                    if (submitted == 1L || start - lastOutputLog >= 1_000_000_000L || ns >= 25_000_000) {
                        lastOutputLog = start
                        emit("async_output outputs=$submitted ptsUs=$pts releaseNs=$ns intervalMaxReleaseNs=$maxOutputReleaseNs")
                        maxOutputReleaseNs = 0L
                    }
                }
            } catch (e: Exception) { if (!closing.get()) onFailure(e) }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            if (!closing.get()) onFailure(e)
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            if (closing.get()) return
            timeline?.let {
                fun number(key: String) = runCatching { format.getInteger(key).toLong() }.getOrDefault(-1)
                it.owner.row(DecoderTimeline.FORMAT, System.nanoTime(), a = number(MediaFormat.KEY_WIDTH), b = number(MediaFormat.KEY_HEIGHT))
            }
            fun value(key: String) = if (format.containsKey(key)) format.getInteger(key).toString() else "absent"
            emit("decoder_output_format width=${value(MediaFormat.KEY_WIDTH)} height=${value(MediaFormat.KEY_HEIGHT)} " +
                "crop=${listOf("crop-left", "crop-top", "crop-right", "crop-bottom").map(::value)}")
        }
    }

    // 0=current and valid, 1=closing, 2=request inactive or Surface invalid.
    private fun disposition(stopped: Boolean = closing.get()): Long = when {
        stopped -> 1
        !current() -> 2
        else -> 0
    }

    private fun pumpSafely() {
        if (closing.get() || !current() || slots.isEmpty()) return
        val ticket = handoff.claim(request) ?: return
        val job = ticket.value
        try {
            val d = checkNotNull(codec)
            val index = slots.removeFirst()
            var start = System.nanoTime()
            job.waitNs = start - job.startNs
            val frame = job.frame
            timeline?.owner?.row(DecoderTimeline.CLAIM, start, frame.id, frame.ptsUs, index.toLong(), slots.size.toLong())
            val buffer = checkNotNull(d.getInputBuffer(index)); buffer.clear()
            check(buffer.remaining() >= frame.size)
            frame.copyTo(buffer)
            job.copyNs = System.nanoTime() - start
            timeline?.owner?.row(DecoderTimeline.QUEUE_BEGIN, System.nanoTime(), frame.id, frame.ptsUs,
                index.toLong(), frame.size.toLong())
            start = System.nanoTime()
            if (closing.get() || !current() || start >= ticket.deadlineNs) return
            try {
                d.queueInputBuffer(index, 0, frame.size, frame.ptsUs, 0)
                job.queueNs = System.nanoTime() - start
                job.queued = true
            } finally {
                timeline?.let {
                    val end = if (job.queued) start + job.queueNs else System.nanoTime()
                    it.owner.row(DecoderTimeline.QUEUE_END, end, frame.id, frame.ptsUs,
                        index.toLong(), if (job.queued) 1 else 0, start)
                    if (job.queued) {
                        val evicted = it.map.queued(frame.id, frame.ptsUs)
                        if (evicted != 0L) it.owner.row(DecoderTimeline.UNRESOLVED_EVICTION, System.nanoTime(), evicted)
                    }
                }
            }
        } catch (e: Exception) {
            if (!closing.get()) onFailure(e)
        } finally {
            handoff.complete(ticket)
            job.done.countDown()
        }
    }

    fun release(): Boolean {
        if (closing.compareAndSet(false, true)) {
            handoff.close()?.let { if (!it.claimed) it.value.done.countDown() }
            if (!handler.post {
                try {
                    codec?.release()
                    releaseOk = true
                } catch (e: Exception) {
                    emit("async_release_error kind=${e.javaClass.simpleName}")
                } finally {
                    codec = null
                    timeline?.owner?.row(DecoderTimeline.OWNER_RELEASE_END, System.nanoTime(), a = if (releaseOk) 1 else 0)
                    released.countDown()
                    thread.quitSafely()
                }
            }) throw IOException("Decoder owner not accepting release")
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        if (!released.await(2, TimeUnit.SECONDS) || !releaseOk) return false
        val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
        if (remaining <= 0) return !thread.isAlive
        thread.join(remaining)
        return !thread.isAlive
    }

    private companion object {
        const val INPUT_LIMIT_NS = 200_000_000L
    }
}

/** Offline policy helper only; AsyncDecoder runtime does not use this clock strategy. */
internal inline fun releaseSurfaceOutput(
    index: Int,
    use: Boolean,
    nanoTime: () -> Long,
    releaseAt: (Int, Long) -> Unit,
    discard: (Int, Boolean) -> Unit,
) {
    if (use) releaseAt(index, nanoTime()) else discard(index, false)
}
