package dev.tvlink.protocol

import java.nio.ByteBuffer
import java.util.ArrayDeque

/** Authenticated control metadata; contains no capability, key, proof or media payload. */
data class MediaBinding(val session: String, val request: Long, val generation: Long, val cause: Cause) {
    enum class Cause { INITIAL, EOF, WRITE, DECODER }
    init {
        require(session.matches(Regex("[0-9A-F]{32}")) && request > 0 && generation > 0)
    }
    fun encode(): ByteArray = ByteBuffer.allocate(SIZE).putInt(VERSION)
        .put(session.toByteArray(Charsets.US_ASCII)).putLong(request).putLong(generation).putInt(cause.ordinal).array()
    fun withPayload(payload: ByteArray): ByteArray = encode() + payload
    companion object {
        const val VERSION = 1
        const val SIZE = 56
        fun parse(bytes: ByteArray, payloadSize: Int = 0): MediaBinding {
            require(bytes.size == SIZE + payloadSize)
            val b = ByteBuffer.wrap(bytes); require(b.int == VERSION)
            val session = ByteArray(32).also { b.get(it) }.toString(Charsets.US_ASCII)
            val request = b.long; val generation = b.long
            val cause = Cause.entries.getOrNull(b.int) ?: error("media_cause")
            return MediaBinding(session, request, generation, cause)
        }
    }
}

/** TV alone allocates generations. Pure, synchronized, terminal cancellation wins over late work.
 * Each transition consumes a bound token; invalid/replayed tokens never alter the current owner. */
class MediaRebindState(val session: String, val request: Long, private val coordinator: Boolean,
                       private val now: () -> Long = System::nanoTime) {
    enum class Phase { AWAIT_CONFIG_IDR, AWAIT_FIRST_FRAME, ACTIVE, PENDING_END, RECOVERING, OFFERED, BOUND, ENDED, FAILED }
    enum class Decision { START, MERGED, REJECTED, EXHAUSTED }
    private var token = MediaBinding(session, request, 1, MediaBinding.Cause.INITIAL)
    private var previous = 0L
    private var previousToken: MediaBinding? = null
    private var endedToken: MediaBinding? = null
    private val attempts = ArrayDeque<Long>()
    private var phase = Phase.AWAIT_CONFIG_IDR
    private var released = false
    private var deadline = 0L
    val binding: MediaBinding @Synchronized get() = token
    val state: Phase @Synchronized get() = phase
    private fun terminal() = phase == Phase.ENDED || phase == Phase.FAILED
    private fun scope(t: MediaBinding) = t.session == session && t.request == request
    @Synchronized fun matches(t: MediaBinding) = !terminal() && t == token
    @Synchronized fun generation(g: Long) = !terminal() && token.generation == g
    @Synchronized fun recovering() = phase in setOf(Phase.RECOVERING, Phase.OFFERED, Phase.BOUND)
    @Synchronized fun input(t: MediaBinding) = t == token && phase == Phase.ACTIVE
    @Synchronized fun callback(g: Long) = token.generation == g && phase in setOf(Phase.AWAIT_CONFIG_IDR, Phase.AWAIT_FIRST_FRAME, Phase.ACTIVE)
    @Synchronized fun awaitNormalEnd(t: MediaBinding): Boolean {
        if (!matches(t) || phase !in setOf(Phase.ACTIVE, Phase.AWAIT_CONFIG_IDR, Phase.AWAIT_FIRST_FRAME)) return false
        phase = Phase.PENDING_END; return true
    }
    @Synchronized fun pendingEnd(t: MediaBinding) = t == token && phase == Phase.PENDING_END
    private fun budget(): Boolean {
        val ns = now()
        while (attempts.isNotEmpty() && ns - attempts.first >= WINDOW_NS) attempts.removeFirst()
        if (attempts.size == 2) { phase = Phase.FAILED; return false }
        attempts.addLast(ns); return true
    }
    @Synchronized fun failure(failed: MediaBinding, authenticated: Boolean, authorized: Boolean): Decision {
        if (!authenticated || !authorized || !scope(failed) || failed.cause == MediaBinding.Cause.INITIAL || terminal()) return Decision.REJECTED
        if (recovering()) return if (failed.generation == previous || failed.generation == token.generation) Decision.MERGED else Decision.REJECTED
        if (failed.generation != token.generation) return Decision.REJECTED
        if (coordinator && !budget()) return Decision.EXHAUSTED
        previousToken = token
        previous = token.generation
        if (coordinator) token = failed.copy(generation = previous + 1)
        phase = Phase.RECOVERING; released = false; deadline = now() + OFFER_NS
        return Decision.START
    }
    /** Only the phone adopts a next-generation offer, and only once. */
    @Synchronized fun adopt(offer: MediaBinding, authenticated: Boolean, authorized: Boolean): Boolean {
        if (coordinator || terminal() || expired() || !authenticated || !authorized || !scope(offer) ||
            offer.cause == MediaBinding.Cause.INITIAL || offer.generation != token.generation + 1 ||
            phase !in setOf(Phase.ACTIVE, Phase.AWAIT_CONFIG_IDR, Phase.AWAIT_FIRST_FRAME, Phase.RECOVERING) ||
            (phase == Phase.RECOVERING && token.generation != previous)) return false
        if (!budget()) return false
        previousToken = token
        previous = token.generation; token = offer; phase = Phase.RECOVERING; released = false
        // A local failure's deadline is never extended by a late remote offer.
        if (deadline == 0L) deadline = now() + OFFER_NS
        return true
    }
    @Synchronized fun resourcesReleased(t: MediaBinding, ok: Boolean): Boolean {
        if (!matches(t) || phase != Phase.RECOVERING) return false
        if (!ok) { phase = Phase.FAILED; return false }
        released = true; return true
    }
    @Synchronized fun offered(t: MediaBinding): Boolean {
        if (!matches(t) || phase != Phase.RECOVERING || !released || expired()) return false
        phase = Phase.OFFERED; return true
    }
    @Synchronized fun bound(t: MediaBinding): Boolean {
        if (!matches(t) || phase != Phase.OFFERED || expired()) return false
        phase = Phase.BOUND; return true
    }
    @Synchronized fun ready(t: MediaBinding): Boolean {
        if (!matches(t) || phase != Phase.BOUND || expired()) return false
        phase = Phase.AWAIT_CONFIG_IDR; deadline = 0; return true
    }
    @Synchronized fun configIdr(g: Long, actualIdr: Boolean): Boolean {
        if (token.generation != g || phase != Phase.AWAIT_CONFIG_IDR || !actualIdr) return false
        phase = Phase.AWAIT_FIRST_FRAME; return true
    }
    @Synchronized fun firstFrame(t: MediaBinding): Boolean {
        if (t != token || phase != Phase.AWAIT_FIRST_FRAME) return false
        phase = Phase.ACTIVE; return true
    }
    @Synchronized fun remainingMs(): Long = if (deadline == 0L) 0 else ((deadline - now() + 999_999) / 1_000_000).coerceIn(0, 5000)
    @Synchronized fun expired(): Boolean = deadline != 0L && now() >= deadline
    @Synchronized fun fail(t: MediaBinding): Boolean {
        if (!matches(t)) return false
        phase = Phase.FAILED; return true
    }
    @Synchronized fun end(t: MediaBinding): Boolean {
        if (!scope(t) || terminal() || (t != token && t != previousToken)) return false
        endedToken = t; phase = Phase.ENDED; deadline = 0; return true
    }
    @Synchronized fun acknowledgeEnd(t: MediaBinding) = phase == Phase.ENDED && scope(t) && (t == endedToken || t == token || t == previousToken)
    @Synchronized fun cancel() { endedToken = token; phase = Phase.ENDED; deadline = 0 }
    companion object { const val WINDOW_NS = 10_000_000_000L; const val OFFER_NS = 5_000_000_000L }
}

/** Only called by media handoff workers. Zero never means an unbounded Thread.join(). */
object MediaThreadHandoff {
    fun stopped(thread: Thread?, budgetMs: Long, maxMs: Long): Boolean {
        require(budgetMs in 1..5000 && maxMs in 1..5000)
        check(thread !== Thread.currentThread()) { "owner_cannot_join_itself" }
        thread?.join(minOf(budgetMs, maxMs))
        return thread?.isAlive != true
    }
}
