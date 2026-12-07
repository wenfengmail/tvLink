package dev.tvlink.protocol

/** Separate from every historical probe quota. Bounds observation, never the product lifetime. */
class SessionTcpWindow(private val enabled: Boolean, private val startNs: Long) {
    private var lastNs=-1L
    private var rows=0
    private var ended=false
    @Synchronized fun admit(nowNs: Long): Boolean {
        if(!enabled || ended || nowNs<startNs || nowNs-startNs>=60_000_000_000L || rows>=600 ||
            lastNs>=0 && nowNs-lastNs<100_000_000L)return false
        lastNs=nowNs;rows++;return true
    }
    @Synchronized fun close() { ended=true }
}
