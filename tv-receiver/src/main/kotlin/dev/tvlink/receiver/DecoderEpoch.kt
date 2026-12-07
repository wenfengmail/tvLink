package dev.tvlink.receiver

/** Request and codec generation are checked together. Old finalizers cannot invalidate a new run. */
internal class DecoderEpoch {
    private var request = 0L
    private var epoch = 0L
    private var highest = 0L
    private var ended = false
    @Synchronized fun begin(id: Long) {
        check(!ended && id > request)
        request = id; epoch = 0; highest = 0
    }
    @Synchronized fun activate(id: Long, generation: Long): Boolean {
        if (ended || request != id || generation <= highest) return false
        epoch = generation; highest = generation
        return true
    }
    @Synchronized fun accepts(id: Long, generation: Long) = !ended && request == id && generation > 0 && epoch == generation
    @Synchronized fun invalidate(id: Long) { if (id == request) epoch = 0 }
    @Synchronized fun close() { ended = true; epoch = 0 }
}
