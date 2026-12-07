package dev.tvlink.receiver

import java.io.File
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.AEADBadTagException
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Isolated synthetic decrypt experiment. Never used by SecureLink. */
internal object CryptoCostPlan {
    val sizes = intArrayOf(1024,8192,32768,65536)
    val variants = listOf("A","B","A","B")
    const val WARMUP=32
    const val MEASURED=256
    const val PER_SIZE=1+WARMUP+MEASURED
    const val TOTAL=4*4*PER_SIZE
    const val LIMIT_NS=60_000_000_000L
    fun nonce(seq: Long): ByteArray {
        require(seq>=0 && seq<Long.MAX_VALUE)
        return ByteBuffer.allocate(12).putInt(0).putLong(seq).array()
    }
    fun clear(size: Int, index: Int)=ByteArray(size) { ((it*31+index*17) and 255).toByte() }
    fun phase(i: Int)=when { i==0 -> "cold";i<=WARMUP -> "warmup";else -> "warm" }
    fun allowed(debug: Boolean, restored: Boolean, idle: Boolean, exclusive: Boolean)=debug && !restored && idle && exclusive
}

internal class CryptoCostLease {
    private val active=AtomicBoolean()
    fun claim(base: File, token: String?): File? {
        if(token==null || !token.matches(Regex("[0-9a-f]{32}")) || !active.compareAndSet(false,true))return null
        return try {
            check(base.mkdirs() || base.isDirectory)
            File(base,token).also { check(it.mkdir()) }
        } catch(_: Exception) { active.set(false);null }
    }
    fun release(joined: Boolean) { if(joined)active.set(false) }
}

internal interface CryptoCostMeter {
    fun cpu(): Long = -1
    fun allocated(): Long = -1
}

internal class CryptoCostRun(private val meter: CryptoCostMeter=object: CryptoCostMeter {},
    private val clock: ()->Long=System::nanoTime, private val stop: AtomicBoolean=AtomicBoolean()) {
    data class Row(val block: Int,val variant: String,val size: Int,val index: Int,val phase: String,
        val totalNs: Long,val createNs: Long,val initNs: Long,val finalNs: Long,
        val cpuNs: Long,val allocatedBytes: Long,val provider: String)
    val rows=ArrayList<Row>(CryptoCostPlan.TOTAL)
    var attempted=0;private set
    var encrypted=0;private set
    var rejectedTags=0;private set
    var reason="unavailable";private set
    var cleared=false;private set
    var begin=0L;private set
    var end=0L;private set
    private fun checkActive() {
        if(stop.get() || Thread.currentThread().isInterrupted)throw InterruptedException()
        if(clock()-begin>=CryptoCostPlan.LIMIT_NS)throw TimeoutException()
    }
    private class TimeoutException: Exception()
    fun cancel() { stop.set(true) }
    fun execute() {
        begin=clock()
        try {
            for((block,variant) in CryptoCostPlan.variants.withIndex()) {
                checkActive()
                val rawKey=ByteArray(16);SecureRandom().nextBytes(rawKey)
                val key=SecretKeySpec(rawKey,"AES")
                var seq=0L
                var reused: Cipher?=null
                try {
                    for(size in CryptoCostPlan.sizes) {
                        // Largest batch <19 MiB. One batch at a time; no payload is persisted.
                        val packets=arrayOfNulls<ByteArray>(CryptoCostPlan.PER_SIZE)
                        val firstSeq=seq
                        try {
                            for(i in packets.indices) {
                                checkActive()
                                val clear=CryptoCostPlan.clear(size,i)
                                try {
                                    val encrypt=Cipher.getInstance("AES/GCM/NoPadding")
                                    encrypt.init(Cipher.ENCRYPT_MODE,key,GCMParameterSpec(128,CryptoCostPlan.nonce(seq)))
                                    // Unique monotonically increasing sequence, never retry encryption.
                                    seq=Math.addExact(seq,1)
                                    packets[i]=encrypt.doFinal(clear);encrypted++
                                } finally { clear.fill(0) }
                            }
                            for(i in packets.indices) {
                                checkActive();attempted++
                                val cpu0=meter.cpu();val alloc0=meter.allocated();val t0=clock()
                                val iv=CryptoCostPlan.nonce(firstSeq+i)
                                val cipher=if(variant=="A") Cipher.getInstance("AES/GCM/NoPadding") else
                                    reused ?: Cipher.getInstance("AES/GCM/NoPadding").also { reused=it }
                                val t1=clock()
                                cipher.init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,iv))
                                val t2=clock()
                                val clear=cipher.doFinal(packets[i])
                                val t3=clock();val cpu1=meter.cpu();val alloc1=meter.allocated()
                                try {
                                    val expected=CryptoCostPlan.clear(size,i)
                                    try { check(clear.contentEquals(expected)) } finally { expected.fill(0) }
                                    checkActive()
                                    rows.add(Row(block,variant,size,i,CryptoCostPlan.phase(i),t3-t0,t1-t0,t2-t1,t3-t2,
                                        if(cpu0>=0 && cpu1>=cpu0)cpu1-cpu0 else -1,
                                        if(alloc0>=0 && alloc1>=alloc0)alloc1-alloc0 else -1,cipher.provider.name))
                                } finally { clear.fill(0);iv.fill(0) }
                            }
                            checkActive()
                            val corrupt=checkNotNull(packets.last()).clone()
                            try {
                                corrupt[corrupt.lastIndex]=(corrupt.last().toInt() xor 1).toByte()
                                val c=Cipher.getInstance("AES/GCM/NoPadding")
                                c.init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,CryptoCostPlan.nonce(firstSeq+packets.lastIndex)))
                                try { c.doFinal(corrupt).fill(0);error("tag accepted") }
                                catch(_: AEADBadTagException) { rejectedTags++ }
                            } finally { corrupt.fill(0) }
                        } finally { packets.forEach { it?.fill(0) };packets.fill(null) }
                    }
                } finally { rawKey.fill(0);reused=null }
            }
            check(rows.size==CryptoCostPlan.TOTAL && rejectedTags==16)
            reason="success"
        } catch(_: InterruptedException) { reason="cancelled" }
        catch(_: TimeoutException) { reason="timeout" }
        catch(_: Exception) { reason="failed" }
        finally { cleared=true;end=clock() }
    }
    /** Called only after worker join; footer written last, never during per-record timing. */
    fun seal(dir: File, joined: Boolean) {
        check(joined && cleared)
        File(dir,"records.csv").bufferedWriter().use { out ->
            out.write("block,variant,size,index,phase,total_ns,create_ns,init_ns,final_ns,cpu_ns,allocated_bytes,provider\n")
            for(r in rows)out.write("${r.block},${r.variant},${r.size},${r.index},${r.phase},${r.totalNs},${r.createNs},${r.initNs},${r.finalNs},${r.cpuNs},${r.allocatedBytes},${r.provider}\n")
        }
        File(dir,"terminal.json").writeText("""{"schema":1,"reason":"$reason","planned":${CryptoCostPlan.TOTAL},"attempted":$attempted,"completed":${rows.size},"encrypted":$encrypted,"tag_rejected":$rejectedTags,"joined":true,"cleared":$cleared,"begin_ns":$begin,"end_ns":$end,"synthetic":true,"repeated_decrypt_only_for_tag_check":true,"end_to_end":false}
""")
    }
}
