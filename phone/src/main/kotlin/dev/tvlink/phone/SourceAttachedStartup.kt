package dev.tvlink.phone

/** Owns one incoming source Surface until a verified target accepts it. No Android or clock dependency. */
internal class SourceAttachedStartup<S>(private val surface: S, private val releaseSurface: (S) -> Unit) {
    private val lock = Any()
    private var running = false
    private var settled = false
    private var cancelled = false

    fun cancel() {
        val release = synchronized(lock) {
            cancelled = true
            if (!running && !settled) { settled = true; true } else false
        }
        if (release) releaseSurface(surface)
    }

    fun <D : Any, R> run(
        validate: () -> Unit,
        active: () -> Boolean,
        create: () -> D,
        bind: (D, S) -> Unit,
        launchAndVerify: (D) -> R,
        releaseDisplay: (D) -> Unit,
        transfer: (D, S) -> Unit,
    ): R {
        synchronized(lock) {
            check(!running && !settled && !cancelled) { "Source startup already closed" }
            running = true
        }
        var display: D? = null
        fun guard() = synchronized(lock) {
            check(!cancelled && active()) { "Source startup cancelled or owner dead" }
        }
        try {
            guard()
            validate()
            guard()
            val owned = create().also { display = it }
            guard()
            bind(owned, surface)
            guard()
            val result = launchAndVerify(owned)
            synchronized(lock) {
                guard()
                transfer(owned, surface)
                settled = true
                running = false
            }
            return result
        } catch (e: Exception) {
            try { display?.let(releaseDisplay) } catch (cleanup: Exception) { e.addSuppressed(cleanup) }
            synchronized(lock) { settled = true; running = false }
            try { releaseSurface(surface) } catch (cleanup: Exception) { e.addSuppressed(cleanup) }
            throw e
        }
    }
}
