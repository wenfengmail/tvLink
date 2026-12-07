package dev.tvlink.protocol

import java.io.IOException
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

/** Bounds both time waiting for the single writer and time spent writing a record. */
internal class SocketWriteDeadline(private val socket: Socket, private val millis: Long = 750) {
    private val lock = ReentrantLock(true)

    fun write(observe: (waitNs: Long, elapsedNs: Long, outcome: String) -> Unit, action: () -> Unit) {
        val start = System.nanoTime()
        val budget = TimeUnit.MILLISECONDS.toNanos(millis)
        var acquired = false
        var wait = 0L
        var outcome = "ok"
        try {
            acquired = lock.tryLock(budget, TimeUnit.NANOSECONDS)
            wait = System.nanoTime() - start
            if (!acquired || wait >= budget) throw timeout()
            val done = AtomicBoolean()
            val alarm = watchdog.schedule({
                if (done.compareAndSet(false, true)) abort()
            }, (budget - (System.nanoTime() - start)).coerceAtLeast(0), TimeUnit.NANOSECONDS)
            var expired = false
            try {
                try { action() } finally {
                    expired = !done.compareAndSet(false, true)
                    alarm.cancel(false)
                }
            } catch (e: Exception) {
                if (expired || System.nanoTime() - start >= budget) throw timeout(e)
                throw e
            }
            if (expired || System.nanoTime() - start >= budget) throw timeout()
        } catch (e: Exception) {
            outcome = if (e is SocketTimeoutException) "deadline" else e.javaClass.simpleName
            abort()
            if (e is InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Socket writer interrupted", e)
            }
            throw e
        } finally {
            if (acquired) lock.unlock()
            observe(wait, System.nanoTime() - start, outcome)
        }
    }

    private fun abort() { runCatching { socket.close() } }
    private fun timeout(cause: Exception? = null) = SocketTimeoutException("Socket write deadline ${millis}ms").apply {
        if (cause != null) initCause(cause)
    }

    private companion object {
        val watchdog = ScheduledThreadPoolExecutor(1) { job ->
            Thread(job, "tvlink-write-watchdog").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
    }
}
