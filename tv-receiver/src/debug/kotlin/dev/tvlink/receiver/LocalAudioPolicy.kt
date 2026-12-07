package dev.tvlink.receiver

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sin

internal enum class LocalAudioVariant(val immediate: Boolean, val blocking: Boolean) {
    immediate_play_nonblocking(true,false), first_pcm_play_nonblocking(false,false), first_pcm_play_blocking(false,true);
    companion object { fun parse(s: String?) = entries.singleOrNull { it.name == s } }
}
internal class LocalAudioLease {
    private val active=AtomicBoolean()
    fun claim(base: File, token: String?, variant: String?): LocalAudioVariant? {
        val v=LocalAudioVariant.parse(variant) ?: return null
        if(token==null || !token.matches(Regex("[0-9a-f]{32}")) || !active.compareAndSet(false,true))return null
        try { check(base.mkdirs() || base.isDirectory); if(!File(base,token).mkdir()) { active.set(false);return null } }
        catch(e: Exception) { active.set(false);return null }
        return v
    }
    fun release() { active.set(false) }
}
internal object LocalAudioPolicy {
    const val PERIOD=10_000_000L
    const val DELAY=500_000_000L
    const val DURATION=30_000_000_000L
    const val COUNT=3000
    const val ATTEMPTS=48
    fun slot(first: Long, now: Long)=((now-first).coerceAtLeast(0)/PERIOD).toInt()
    fun advance(offset: Int, n: Int, size: Int): Int { require(n>=0 && n<=size-offset && n%4==0);return offset+n }
    fun fixture(index: Int): ByteArray {
        require(index in 0 until COUNT)
        val pcm=ByteArray(1920)
        for(i in 0 until 480) {
            val n=index.toLong()*480+i
            val s=if(n%48000<12000) (2400*(sin(2*Math.PI*440*n/48000)+sin(2*Math.PI*880*n/48000)+sin(2*Math.PI*1760*n/48000))).toInt().toShort().toInt() else 0
            val o=i*4;pcm[o]=s.toByte();pcm[o+1]=(s shr 8).toByte();pcm[o+2]=pcm[o];pcm[o+3]=pcm[o+1]
        }
        return pcm
    }
}
