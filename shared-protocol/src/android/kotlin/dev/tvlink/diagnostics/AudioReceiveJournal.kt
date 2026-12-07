package dev.tvlink.diagnostics

import dev.tvlink.protocol.AudioReceiveObserver
import dev.tvlink.protocol.AudioReceiveSpsc
import java.io.Closeable
import java.io.File

internal class AudioReceiveJournal(file: File) : AudioReceiveObserver, Closeable {
    private val journal=AudioReceiveSpsc(output={ file.bufferedWriter(Charsets.US_ASCII) }, onFailure={
        runCatching { File(file.parentFile,file.name+".writer-error").writeText("1\n") }
    })
    private val row=LongArray(AudioReceiveObserver.WIDTH)
    override val active get() = journal.active
    override fun beginAttempt(attempt: Long) = journal.beginAttempt(attempt)
    override fun endAttempt(row: LongArray) = journal.endAttempt(row)
    fun handoff(attempt: Long, seq: Long, now: Long, queueSize: Long, dropped: Long, request: Long, generation: Long, excluded: Boolean = false) {
        if(attempt<1)return
        row.fill(0);row[0]=if(excluded)3 else 2;row[1]=attempt;row[7]=now;row[9]=seq;row[10]=-1
        row[12]=dropped;row[14]=request;row[15]=generation;row[18]=queueSize
        journal.handoff(row)
    }
    override fun close() = journal.close()
}
