package dev.tvlink.receiver

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

internal object AacIsolationPolicy {
    const val AGE = 80_000_000L
    const val DURATION = 10_000_000_000L
    const val SLOTS = 469
    fun due(start: Long, seq: Int): Long { require(start>=0 && seq in 0..SLOTS);return start+seq.toLong()*1024*1_000_000_000/48000 }
    fun pts(seq: Int)=seq.toLong()*1024*1_000_000/48000
    fun missed(start: Long, seq: Int, now: Long)=now>=due(start,seq+1)
    fun unpack(bytes: ByteArray): List<ByteArray> {
        require(bytes.size>=8 && bytes.copyOfRange(0,4).contentEquals("AACI".toByteArray()))
        val count=(4..7).fold(0) { n,i -> (n shl 8) or (bytes[i].toInt() and 255) };require(count in SLOTS..512)
        var pos=8
        val out=List(count) {
            require(pos+2<=bytes.size);val size=((bytes[pos].toInt() and 255) shl 8) or (bytes[pos+1].toInt() and 255);pos+=2
            require(size in 1..2048 && pos+size<=bytes.size)
            bytes.copyOfRange(pos,pos+size).also { pos+=size }
        };require(pos==bytes.size);return out
    }
}
internal class AacIsolationPending {
    data class Input(val seq: Int,val admitted: Long,val begin: Long,val end: Long)
    val entries=linkedMapOf<Long,Input>()
    var submitted=0;private set
    private var lastOutput=-1L
    fun admit(now: Long) { check(entries.size<3) { "PENDING_LIMIT" };checkAge(now) }
    fun checkAge(now: Long) { check(entries.values.none { now<it.admitted || now-it.admitted>=AacIsolationPolicy.AGE }) { "DECODER_AGE" } }
    fun add(input: Input) { admit(input.end);check(input.begin>=input.admitted && input.end>=input.begin && input.end-input.admitted<AacIsolationPolicy.AGE);check(entries.put(AacIsolationPolicy.pts(input.seq),input)==null);submitted++ }
    fun output(pts: Long,now: Long): Pair<Input,Int> {
        checkAge(now);check(pts>=0 && pts>lastOutput) { "UNSUPPORTED_PTS_ORDER" }
        val input=checkNotNull(entries[pts]) { "UNSUPPORTED_PTS_UNKNOWN" }
        val later=submitted-input.seq-1;check(later>=0);entries.remove(pts);lastOutput=pts;return input to later
    }
}
internal class AacIsolationLease {
    private val active=AtomicBoolean()
    fun claim(base: File,token: String?): Boolean {
        if(token==null || !Regex("[0-9a-f]{32}").matches(token) || !active.compareAndSet(false,true))return false
        return try { check(base.mkdirs() || base.isDirectory);File(base,token).mkdir().also { if(!it)active.set(false) } } catch(e: Exception) {active.set(false);false}
    }
    fun acknowledge(cleanup: Boolean, elapsed: Long) { if(cleanup && elapsed in 0..2_000_000_000L)active.set(false) }
}

internal object AacIsolationCleanup {
    const val BUDGET=2_000_000_000L
    fun remaining(origin: Long,now: Long): Long {require(origin>=0 && now>=origin);return (BUDGET-(now-origin)).coerceAtLeast(0)}
    fun acknowledged(origin: Long,now: Long,ownerAlive: Boolean,released: Boolean)=origin>=0 && now>=origin && now-origin<=BUDGET && !ownerAlive && released
}
