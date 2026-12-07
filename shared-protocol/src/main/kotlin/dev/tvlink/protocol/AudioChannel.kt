package dev.tvlink.protocol

import java.io.Closeable
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Only transported inside an authenticated control record. Never stringify a capability. */
class AudioOffer private constructor(val session: String, val request: Long, val port: Int, private val capability: ByteArray,
                                     val generation: Long = 1, val cause: MediaBinding.Cause = MediaBinding.Cause.INITIAL) {
    val mediaBinding get() = MediaBinding(session, request, generation, cause)
    fun encode(): ByteArray = if (generation == 1L) ByteBuffer.allocate(64).putInt(101).put(session.toByteArray(Charsets.US_ASCII))
        .putLong(request).putInt(port).put(capability).array()
        else ByteBuffer.allocate(80).putInt(2).put(mediaBinding.encode()).putInt(port).put(capability).array()
    fun binding(): ByteArray = if (generation == 1L) ByteBuffer.allocate(44).putInt(101).put(session.toByteArray(Charsets.US_ASCII)).putLong(request).array() else mediaBinding.encode()
    fun secretForConnection() = java.security.MessageDigest.getInstance("SHA-256").digest("tvlink-audio-v1".toByteArray() + capability).copyOf(16)
    fun erase() = capability.fill(0)
    /** The complete connect/proof/bind has one 5000 ms budget; no legacy 8 s handshake extension. */
    fun connect(socket: Socket, address: InetAddress, budgetMs: Long): SecureLink {
        require(budgetMs in 1..5000)
        val alarm = AudioListener.alarms.schedule({ runCatching { socket.close() } }, budgetMs, TimeUnit.MILLISECONDS)
        val code = secretForConnection()
        try {
            socket.connect(InetSocketAddress(address, port), budgetMs.toInt())
            val peer = SecureLink.authenticate(socket, code, phone = true)
            peer.write(SecureLink.Type.AUDIO_BIND, request, binding())
            check(!socket.isClosed)
            return peer
        } catch (e: Exception) { socket.close(); throw e }
        finally { alarm.cancel(false); code.fill(0) }
    }
    companion object {
        fun create(session: String, request: Long, port: Int, generation: Long = 1, cause: MediaBinding.Cause = MediaBinding.Cause.INITIAL): AudioOffer {
            validate(session, request, port)
            require(generation > 0 && (generation == 1L) == (cause == MediaBinding.Cause.INITIAL))
            return AudioOffer(session, request, port, SecureLink.newCode(), generation, cause)
        }
        fun parse(bytes: ByteArray, session: String, request: Long): AudioOffer {
            require(bytes.size == 64)
            val b = ByteBuffer.wrap(bytes)
            require(b.int == 101)
            val actual = ByteArray(32).also { b.get(it) }.toString(Charsets.US_ASCII)
            val id = b.long; val port = b.int
            validate(actual, id, port)
            require(actual == session && id == request) { "stale_audio_offer" }
            return AudioOffer(actual, id, port, ByteArray(16).also { b.get(it) })
        }
        fun parseRebind(bytes: ByteArray, session: String, request: Long): AudioOffer {
            require(bytes.size == 80)
            val b = ByteBuffer.wrap(bytes); require(b.int == 2)
            val token = MediaBinding.parse(ByteArray(MediaBinding.SIZE).also { b.get(it) })
            require(token.session == session && token.request == request && token.generation > 1 && token.cause != MediaBinding.Cause.INITIAL)
            val port = b.int; validate(session, request, port)
            return AudioOffer(session, request, port, ByteArray(16).also { b.get(it) }, token.generation, token.cause)
        }
        private fun validate(session: String, request: Long, port: Int) {
            require(session.matches(Regex("[0-9A-F]{32}")) && request > 0 && port in 1..65535)
        }
    }
}

/** One request, one successful two-way proof. Unauthenticated arrivals never consume the offer.
 * Two bounded handshake slots, no waiting task queue, a 750 ms total attempt limit and a
 * 5000 ms total offer lifetime. IP/name play no part in admission. */
class AudioListener(
    session: String, request: Long, private val current: () -> Boolean,
    private val accepted: (SecureLink) -> Unit, private val failed: (Exception) -> Unit,
    generation: Long = 1, cause: MediaBinding.Cause = MediaBinding.Cause.INITIAL, budgetMs: Long = 5000,
) : Closeable {
    private val server = ServerSocket(0, 2)
    val offer = AudioOffer.create(session, request, server.localPort, generation, cause)
    private val closed = AtomicBoolean()
    private val claimed = AtomicBoolean()
    private val attempts = ConcurrentHashMap.newKeySet<Socket>()
    private val slots = Semaphore(2)
    private val workers = Executors.newFixedThreadPool(2)
    private val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs.also { require(it in 1..5000) })

    private var acceptThread: Thread? = null
    fun closeAndAwait(): Boolean {
        close()
        val deadline=System.nanoTime()+1_000_000_000L
        if(!MediaThreadHandoff.stopped(acceptThread,1000,1000)) return false
        val left=(deadline-System.nanoTime()).coerceAtLeast(0)
        return workers.awaitTermination(left,TimeUnit.NANOSECONDS)
    }

    fun start() { acceptThread = Thread({
        try {
            server.soTimeout = 100
            while (!closed.get() && !claimed.get() && current()) {
                if (System.nanoTime() >= deadline) throw SocketTimeoutException("audio_offer_timeout_5000ms")
                val socket = try { server.accept() } catch (_: SocketTimeoutException) { continue }
                if (!slots.tryAcquire()) { socket.close(); continue }
                attempts.add(socket)
                try { workers.execute { authenticate(socket) } } catch (e: Exception) {
                    attempts.remove(socket); socket.close(); slots.release()
                    if (!closed.get()) throw e
                }
            }
        } catch (e: Exception) {
            if (!closed.get() && !claimed.get() && current()) failed(e)
        } finally { close() }
    }, "tvlink-audio-accept").apply { start() } }

    private fun authenticate(socket: Socket) {
        val code = offer.secretForConnection()
        val attemptDeadline = minOf(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(750), deadline)
        val alarm = alarms.schedule({ runCatching { socket.close() } },
            (attemptDeadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
        var peer: SecureLink? = null
        var wonAdmission = false
        try {
            peer = SecureLink.authenticate(socket, code, phone = false)
            val bind = peer.read()
            check(bind.type == SecureLink.Type.AUDIO_BIND && bind.request == offer.request && bind.bytes.contentEquals(offer.binding()))
            // Final admission is serialized with cancellation; only proof+binding can claim.
            synchronized(this) {
                check(!closed.get() && current() && !socket.isClosed && System.nanoTime() < attemptDeadline)
                check(claimed.compareAndSet(false, true))
                wonAdmission = true
                alarm.cancel(false)
                socket.soTimeout = 0 // Idle audio is legal. The independent control heartbeat owns liveness.
                attempts.remove(socket)
            }
            accepted(peer)
            peer = null // ownership transferred to the request
        } catch (e: Exception) {
            // Reject without recording secret/proof/peer details or revoking a legitimate offer.
            if (wonAdmission && current()) failed(e)
        } finally {
            alarm.cancel(false); code.fill(0); peer?.close()
            if (attempts.remove(socket)) runCatching { socket.close() }
            slots.release()
        }
    }

    @Synchronized override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { server.close() }
        attempts.forEach { runCatching { it.close() } }
        workers.shutdownNow(); offer.erase()
    }

    companion object {
        internal val alarms = ScheduledThreadPoolExecutor(1) { job -> Thread(job, "tvlink-audio-auth-deadline").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true }
    }
}

