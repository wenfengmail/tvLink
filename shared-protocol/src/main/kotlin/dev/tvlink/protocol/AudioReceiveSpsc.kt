package dev.tvlink.protocol

import java.io.Closeable
import java.io.Writer
import java.util.concurrent.atomic.AtomicLong

/** Short admission/publication fence, single receive producer, separate bounded writer. */
class AudioReceiveSpsc(private val output: () -> Writer, private val capacity: Int=20000,
    private val durationNs: Long=60_000_000_000L, private val clock: () -> Long=System::nanoTime,
    private val onFailure: () -> Unit = {}, private val graceNs: Long=100_000_000L) : AudioReceiveObserver, Closeable {
    private val started=clock()
    private val fence=Any()
    private val rows=Array(capacity) { LongArray(AudioReceiveObserver.WIDTH) }
    private var produced=0
    private var accepting=true
    private var closeRequested=0L
    private var closeWall=0L
    private var inflight=0L
    private var pendingComplete=false
    private var incomplete=false
    val loss=AtomicLong()
    val late=AtomicLong()
    @Volatile var capped=false; private set
    @Volatile var writerError=false; private set
    @Volatile var sealed=false; private set
    private var finalized=false
    init { require(capacity in 2..20000 && durationNs in 1..60_000_000_000L && graceNs in 1..100_000_000L) }
    private fun requestClose() {
        if(accepting) { accepting=false;closeRequested=clock();closeWall=System.nanoTime() }
    }
    private fun expire() { if(clock()-started>=durationNs)requestClose() }
    override val active get() = synchronized(fence) { expire();accepting && !writerError }
    override fun beginAttempt(attempt: Long): Boolean = synchronized(fence) {
        expire()
        if(!accepting || writerError || finalized)return@synchronized false
        if(inflight!=0L) { incomplete=true;requestClose();return@synchronized false }
        // Reserve attempt plus its possible handoff before media work starts.
        if(produced+2>capacity) { capped=true;loss.incrementAndGet();requestClose();return@synchronized false }
        inflight=attempt;pendingComplete=false;true
    }
    override fun endAttempt(row: LongArray): Boolean = synchronized(fence) {
        if(finalized || writerError)return@synchronized false
        if(!accepting && System.nanoTime()-closeWall>=graceNs) { incomplete=true;return@synchronized false }
        if(row.size!=AudioReceiveObserver.WIDTH || row[1]!=inflight || pendingComplete) {
            incomplete=true;requestClose();return@synchronized false
        }
        row.copyInto(rows[produced++]);pendingComplete=row[18]==2L
        if(!pendingComplete)inflight=0
        true
    }
    fun handoff(row: LongArray): Boolean = synchronized(fence) {
        if(finalized || writerError)return@synchronized false
        if(!accepting && System.nanoTime()-closeWall>=graceNs) { incomplete=true;return@synchronized false }
        if(!pendingComplete || row.size!=AudioReceiveObserver.WIDTH || row[1]!=inflight || row[0] !in 2L..3L) {
            incomplete=true;requestClose();return@synchronized false
        }
        row.copyInto(rows[produced++]);pendingComplete=false;inflight=0;true
    }
    private val writer=Thread({
        try {
            output().use { out ->
                out.write("kind,attempt,prev_end,start,socket_begin,socket_end,auth_end,post_end,bytes,sequence,source_receipt,packets,drops,rejects,owner_request,generation,current_before,current_after,outcome\n")
                var consumed=0
                while(true) {
                    val finish=synchronized(fence) {
                        expire()
                        if(!accepting && inflight!=0L && System.nanoTime()-closeWall>=graceNs)incomplete=true
                        if(!accepting && (inflight==0L || incomplete))finalized=true
                        finalized
                    }
                    val available=synchronized(fence) { produced }
                    while(consumed<available)out.write(rows[consumed++].joinToString(",")+"\n")
                    if(finish)break
                    Thread.sleep(2)
                }
                val footer=synchronized(fence) {
                    "#footer,$produced,${loss.get()},${late.get()},${if(capped)1 else 0},0,${clock()},$started,$durationNs,$closeRequested,$inflight,${if(incomplete)1 else 0},$graceNs,2\n"
                }
                out.write(footer);out.flush()
            }
            sealed=true
        } catch (_: Exception) { synchronized(fence) { writerError=true;requestClose();finalized=true };runCatching(onFailure) }
    },"tvlink-audio-receive-journal").apply { isDaemon=true;start() }
    override fun close() { synchronized(fence) { requestClose() } }
    fun awaitSeal(timeoutMs: Long): Boolean { require(timeoutMs>0);writer.join(timeoutMs);return sealed && !writerError }
}
