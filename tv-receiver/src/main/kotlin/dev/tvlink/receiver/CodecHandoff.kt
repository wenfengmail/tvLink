package dev.tvlink.receiver

/** At most one record, including while the codec is consuming it. Never evict a reference frame. */
internal class CodecHandoff<T : Any>(private val nowNs: () -> Long = System::nanoTime) {
    class Entry<T>(val request: Long, val value: T, val deadlineNs: Long) {
        internal var claimed = false
    }

    private var entry: Entry<T>? = null
    private var closed = false

    @Synchronized fun offer(request: Long, value: T, deadlineNs: Long): Entry<T>? {
        if (closed || entry != null || request <= 0 || nowNs() >= deadlineNs) return null
        return Entry(request, value, deadlineNs).also { entry = it }
    }

    @Synchronized fun claim(request: Long): Entry<T>? {
        val current = entry ?: return null
        if (closed || current.request != request || current.claimed || nowNs() >= current.deadlineNs) return null
        current.claimed = true
        return current
    }

    @Synchronized fun complete(ticket: Entry<T>) {
        if (entry === ticket) entry = null
    }

    @Synchronized fun close(): Entry<T>? {
        closed = true
        return entry.also { entry = null }
    }
}
