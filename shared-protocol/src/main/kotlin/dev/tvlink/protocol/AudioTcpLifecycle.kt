package dev.tvlink.protocol

/** Serializes evidence creation with cancellation; diagnostic failures cannot close media. */
class AudioTcpLifecycle<T : AudioTcpLifecycle.Observer> {
    interface Observer {
        fun close()
        fun afterSocketClose()
    }
    @Volatile var observer: T? = null
        private set
    private var ended = false
    private var attempted = false
    @Synchronized fun attach(current: Boolean, factory: () -> T?): Boolean {
        if (ended || attempted || !current) return false
        attempted = true
        observer = runCatching(factory).getOrNull()
        return observer != null
    }
    @Synchronized fun closeSocket(closeSocket: () -> Unit) {
        if (ended) return
        ended = true
        runCatching { observer?.close() }
        try { closeSocket() } finally { runCatching { observer?.afterSocketClose() } }
    }
}
