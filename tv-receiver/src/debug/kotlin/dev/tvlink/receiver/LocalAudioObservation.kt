package dev.tvlink.receiver

/** Executed by the harness for every polled block, including cutoff interruption. */
internal inline fun localAudioObservation(body: () -> Unit, finalize: () -> Unit) {
    try { body() } finally { finalize() }
}
