package dev.tvlink.diagnostics

import dev.tvlink.timing.NumericJournal
import java.io.Closeable
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Numeric-only bounded audio evidence. All file work belongs to independent writers. */
internal class AudioNumericJournal(directory: File, request: Long, generation: Long, stride: Long) : Closeable {
    private val start=System.nanoTime()
    private val ended=AtomicBoolean()
    private val timer=Executors.newSingleThreadScheduledExecutor { r -> Thread(r,"tvlink-audio-journal-bound").apply { isDaemon=true } }
    private val journal=NumericJournal(70,7000,512,onFailure={ e ->
        runCatching { File(directory,"writer-error.txt").writeText(e.javaClass.simpleName) }
        android.util.Log.w("TvLinkAudio","numericWriterError=${e.javaClass.simpleName}")
    }) { File(directory,"audio.v1.bin").outputStream() }
    init {
        journal.record(1,start,request,-1,generation,60_000_000_000L,48000,stride)
        timer.schedule({ close() },60,TimeUnit.SECONDS)
    }
    fun row(kind: Long, seq: Long=-1, receipt: Long=-1, a: Long=0,b: Long=0,c: Long=0,d: Long=0) {
        val now=System.nanoTime()
        if(!ended.get() && now-start<60_000_000_000L) journal.record(kind,now,seq,receipt,a,b,c,d)
    }
    override fun close() {
        if(ended.compareAndSet(false,true)) { journal.finish(System.nanoTime());timer.shutdown() }
    }
}
