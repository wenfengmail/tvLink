package dev.tvlink.phone

import java.io.Closeable

internal interface PhoneAudioWorker : Closeable {
    fun start()
    fun closeAndAwait(): Boolean
    fun discardUnstarted()
}
