package dev.tvlink.protocol

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** One EOF wait on the audio receiver only; no media lifetime extension. */
class AudioEofIntent {
    private val intent=CountDownLatch(1)
    fun normal() { intent.countDown() }
    fun awaitNormal(): Boolean = try { intent.await(200, TimeUnit.MILLISECONDS) }
    catch (_: InterruptedException) { Thread.currentThread().interrupt(); intent.count==0L }
}
