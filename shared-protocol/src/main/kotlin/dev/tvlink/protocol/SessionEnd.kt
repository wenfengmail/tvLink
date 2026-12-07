package dev.tvlink.protocol

import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** One-shot terminal exchange on an already authenticated control connection. No media token. */
class SessionEndState(private val session: String, private val phone: Boolean) {
    init { require(session.matches(Regex("[0-9A-F]{32}"))) }
    var ending = false; private set
    private var cleaned = false
    private var localSent = false
    private var localAck = false
    private var peerEnd = false
    private var peerAckWritten = false
    private var failed = false
    @Synchronized fun request() { ending = true }
    @Synchronized fun cleaned() { cleaned = true }
    @Synchronized fun fail() { failed = true }
    @Synchronized fun cleanedForEnd() = cleaned
    @Synchronized fun complete() = !failed && cleaned &&
        (if (localSent) localAck && (!peerEnd || peerAckWritten) else peerEnd && peerAckWritten)
    @Synchronized fun metadata(role: Boolean = phone): ByteArray = ByteBuffer.allocate(38)
        .putInt(0x544c4531).put(1.toByte()).put(if (role) 1.toByte() else 2.toByte())
        .put(session.toByteArray(Charsets.US_ASCII)).array()
    @Synchronized fun receive(message: SecureLink.Message) {
        check(!failed && !complete()) { "late_session_end" }
        check(message.request == 0L) { "session_end_request" }
        when (message.type) {
            SecureLink.Type.SESSION_END -> {
                check(!peerEnd && message.bytes.contentEquals(metadata(!phone))) { "invalid_session_end" }
                peerEnd = true; ending = true
            }
            SecureLink.Type.SESSION_END_ACK -> {
                check(localSent && !localAck && message.bytes.contentEquals(metadata())) { "invalid_session_end_ack" }
                localAck = true
            }
            else -> error("invalid_session_end_type")
        }
    }
    /** Called by the terminal writer only, after target cleanup. Peer-first coalesces unsent local intent. */
    @Synchronized fun next(): SecureLink.Message? {
        if (failed || !ending || !cleaned) return null
        if (peerEnd && !peerAckWritten) return SecureLink.Message(SecureLink.Type.SESSION_END_ACK, 0, metadata(!phone))
        if (!peerEnd && !localSent) {
            localSent = true
            return SecureLink.Message(SecureLink.Type.SESSION_END, 0, metadata())
        }
        return null
    }
    @Synchronized fun written(type: SecureLink.Type) {
        if (type == SecureLink.Type.SESSION_END_ACK) peerAckWritten = true
    }
}

/** Dedicated bounded terminal writer bypasses ordinary input/recovery queues; never writes on UI. */
class SessionEndExchange(
    private val link: SecureLink, phone: Boolean,
    private val finished: () -> Unit, private val failed: (Throwable) -> Unit,
) : Closeable {
    val state = SessionEndState(link.sessionId, phone)
    private val worker = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(4))
    private val notified = java.util.concurrent.atomic.AtomicBoolean()
    fun request() = state.request()
    fun cleaned() { state.cleaned(); pump(false) }
    fun receive(message: SecureLink.Message, revokeAndCleanup: () -> Unit) {
        state.receive(message)
        if (message.type == SecureLink.Type.SESSION_END) revokeAndCleanup()
        // The reader waits only for this bounded writer turn, preventing EOF racing an ACK flush.
        pump(true)
    }
    private fun pump(await: Boolean) {
        try {
            val future = worker.submit {
                try {
                    state.next()?.let { msg -> link.write(msg.type, msg.request, msg.bytes); state.written(msg.type) }
                    if (state.complete() && notified.compareAndSet(false, true)) finished()
                } catch (e: Exception) { fail(e) }
            }
            if (await) future.get(5, TimeUnit.SECONDS) // Existing control read budget; wire write stays 750ms.
        } catch (e: Exception) { fail(e) }
    }
    private fun fail(error: Throwable) { state.fail(); if (notified.compareAndSet(false, true)) failed(error) }
    override fun close() { worker.shutdownNow() }
}
