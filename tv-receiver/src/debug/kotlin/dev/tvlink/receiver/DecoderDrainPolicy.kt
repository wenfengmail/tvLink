package dev.tvlink.receiver

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

internal enum class DrainVariant { async_original, sync_drain;
    companion object { fun parse(s: String?) = entries.singleOrNull { it.name == s } }
}
internal class DecoderDrainLease {
    private val active = AtomicBoolean()
    fun claim(base: File, token: String?, variant: String?): DrainVariant? {
        val v = DrainVariant.parse(variant) ?: return null
        if (token == null || !token.matches(Regex("[0-9a-f]{32}")) || !active.compareAndSet(false,true)) return null
        try { check(base.mkdirs() || base.isDirectory); check(File(base,token).mkdir()) }
        catch (_: Exception) { active.set(false); return null }
        return v
    }
    fun release(safe: Boolean) { if (safe) active.set(false) }
}
internal object DecoderDrainPolicy {
    const val INPUT_NS = 200_000_000L
    const val DRAIN_NS = 2_500_000_000L
    const val POLL_US = 10_000L
    fun valid(due: Long, begin: Long, end: Long, queued: Boolean) =
        queued && begin >= due && begin-due < 100_000_000L && end >= begin && end-begin < INPUT_NS
    /** One shared deadline; never release the codec if any worker remains alive. */
    fun join(threads: List<Thread>, budgetNs: Long = 2_000_000_000L): Boolean {
        val end = System.nanoTime()+budgetNs
        for (t in threads) {
            val left = end-System.nanoTime()
            if (t.isAlive && left > 0) t.join(left/1_000_000L, (left%1_000_000L).toInt())
        }
        return threads.none { it.isAlive }
    }
}
