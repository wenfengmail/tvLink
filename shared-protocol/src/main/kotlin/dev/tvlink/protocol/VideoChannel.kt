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
class VideoOffer private constructor(val session: String, val request: Long, val port: Int, private val capability: ByteArray,
                                     val generation: Long = 1, val cause: MediaBinding.Cause = MediaBinding.Cause.INITIAL) {
    val mediaBinding get() = MediaBinding(session, request, generation, cause)
    fun encode(): ByteArray = if (generation == 1L) ByteBuffer.allocate(64).putInt(1).put(session.toByteArray(Charsets.US_ASCII))
        .putLong(request).putInt(port).put(capability).array()
        else ByteBuffer.allocate(80).putInt(2).put(mediaBinding.encode()).putInt(port).put(capability).array()
    fun binding(): ByteArray = if (generation == 1L) ByteBuffer.allocate(44).putInt(1).put(session.toByteArray(Charsets.US_ASCII)).putLong(request).array() else mediaBinding.encode()
    fun secretForConnection() = capability.copyOf()
    fun erase() = capability.fill(0)
    /** The complete connect/proof/bind has one 5000 ms budget; no legacy 8 s handshake extension. */
    fun connect(socket: Socket, address: InetAddress, budgetMs: Long): SecureLink {
        require(budgetMs in 1..5000)
        val alarm = VideoListener.alarms.schedule({ runCatching { socket.close() } }, budgetMs, TimeUnit.MILLISECONDS)
        val code = secretForConnection()
        try {
            socket.connect(InetSocketAddress(address, port), budgetMs.toInt())
            val peer = SecureLink.authenticate(socket, code, phone = true)
            peer.write(SecureLink.Type.VIDEO_BIND, request, binding())
            check(!socket.isClosed)
            return peer
        } catch (e: Exception) { socket.close(); throw e }
        finally { alarm.cancel(false); code.fill(0) }
    }
    companion object {
        fun create(session: String, request: Long, port: Int, generation: Long = 1, cause: MediaBinding.Cause = MediaBinding.Cause.INITIAL): VideoOffer {
            validate(session, request, port)
            require(generation > 0 && (generation == 1L) == (cause == MediaBinding.Cause.INITIAL))
            return VideoOffer(session, request, port, SecureLink.newCode(), generation, cause)
        }
        fun parse(bytes: ByteArray, session: String, request: Long): VideoOffer {
            require(bytes.size == 64)
            val b = ByteBuffer.wrap(bytes)
            require(b.int == 1)
            val actual = ByteArray(32).also { b.get(it) }.toString(Charsets.US_ASCII)
            val id = b.long; val port = b.int
            validate(actual, id, port)
            require(actual == session && id == request) { "stale_video_offer" }
            return VideoOffer(actual, id, port, ByteArray(16).also { b.get(it) })
        }
        fun parseRebind(bytes: ByteArray, session: String, request: Long): VideoOffer {
            require(bytes.size == 80)
            val b = ByteBuffer.wrap(bytes); require(b.int == 2)
            val token = MediaBinding.parse(ByteArray(MediaBinding.SIZE).also { b.get(it) })
            require(token.session == session && token.request == request && token.generation > 1 && token.cause != MediaBinding.Cause.INITIAL)
            val port = b.int; validate(session, request, port)
            return VideoOffer(session, request, port, ByteArray(16).also { b.get(it) }, token.generation, token.cause)
        }
        private fun validate(session: String, request: Long, port: Int) {
            require(session.matches(Regex("[0-9A-F]{32}")) && request > 0 && port in 1..65535)
        }
    }
}

/** One request, one successful two-way proof. Unauthenticated arrivals never consume the offer.
 * Two bounded handshake slots, no waiting task queue, a 750 ms total attempt limit and a
 * 5000 ms total offer lifetime. IP/name play no part in admission. */
class VideoListener(
    session: String, request: Long, private val current: () -> Boolean,
    private val accepted: (SecureLink) -> Unit, private val failed: (Exception) -> Unit,
    generation: Long = 1, cause: MediaBinding.Cause = MediaBinding.Cause.INITIAL, budgetMs: Long = 5000,
) : Closeable {
    private val server = ServerSocket(0, 2)
    val offer = VideoOffer.create(session, request, server.localPort, generation, cause)
    private val closed = AtomicBoolean()
    private val claimed = AtomicBoolean()
    private val attempts = ConcurrentHashMap.newKeySet<Socket>()
    private val slots = Semaphore(2)
    private val workers = Executors.newFixedThreadPool(2)
    private val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs.also { require(it in 1..5000) })

    fun start() = Thread({
        try {
            server.soTimeout = 100
            while (!closed.get() && !claimed.get() && current()) {
                if (System.nanoTime() >= deadline) throw SocketTimeoutException("video_offer_timeout_5000ms")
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
    }, "tvlink-video-accept").start()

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
            check(bind.type == SecureLink.Type.VIDEO_BIND && bind.request == offer.request && bind.bytes.contentEquals(offer.binding()))
            // Final admission is serialized with cancellation; only proof+binding can claim.
            synchronized(this) {
                check(!closed.get() && current() && !socket.isClosed && System.nanoTime() < attemptDeadline)
                check(claimed.compareAndSet(false, true))
                wonAdmission = true
                alarm.cancel(false)
                socket.soTimeout = 0 // Idle video is legal. The independent control heartbeat owns liveness.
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
        internal val alarms = ScheduledThreadPoolExecutor(1) { job -> Thread(job, "tvlink-video-auth-deadline").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true }
    }
}

/** Fail closed FIFO: at most four copied packets / 2 MiB INCLUDING the in-flight writer.
 * No delta frame eviction. Overflow or 200 ms queued age ends the request; GOP recovery is
 * deliberately not implemented in this first channel-isolation candidate. */
class BoundedVideoQueue(private val now: () -> Long = System::nanoTime) : Closeable {
    class Packet(val type: SecureLink.Type, val bytes: ByteArray, val frame: Long, val enqueuedNs: Long)
    private val queue = java.util.ArrayDeque<Packet>()
    private var inFlight: Packet? = null
    private var bytes = 0
    private var closed = false
    val retainedBytes: Int @Synchronized get() = bytes
    /** Serialize the last codec copy with stop; a stopped producer allocates no packet. */
    @Synchronized fun copyIfOpen(copy: () -> ByteArray): ByteArray? = if (closed) null else copy()
    @Synchronized fun offer(type: SecureLink.Type, data: ByteArray, frame: Long = 0) {
        check(type == SecureLink.Type.CONFIG || type == SecureLink.Type.START || type == SecureLink.Type.FRAME)
        check(!closed && queue.size + (if (inFlight == null) 0 else 1) < 4 && bytes + data.size <= SecureLink.MAX_PAYLOAD) { "video_queue_capacity" }
        queue.addLast(Packet(type, data, frame, now())); bytes += data.size
    }
    @Synchronized fun poll(): Packet? {
        if (closed) return null
        check(inFlight == null)
        val packet = queue.peekFirst() ?: return null
        check(now() - packet.enqueuedNs < 200_000_000L) { "video_queue_age_200ms" }
        queue.removeFirst()
        inFlight = packet
        return packet
    }
    @Synchronized fun complete(packet: Packet) {
        if (inFlight === packet) { bytes -= packet.bytes.size; inFlight = null }
    }
    @Synchronized override fun close() { closed = true; queue.clear(); bytes = inFlight?.bytes?.size ?: 0 }
}
