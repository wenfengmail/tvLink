package dev.tvlink.receiver

import dev.tvlink.protocol.SecureLink
import java.io.Closeable

internal interface TvAudioWorker : Closeable {
    fun start()
    fun closeAndAwait(): Boolean
    fun discardUnstarted()
    fun normalIntent()
    fun owns(channel: SecureLink): Boolean
}
