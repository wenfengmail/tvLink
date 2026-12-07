package dev.tvlink.phone

/** Validation runs under the actual Binder caller; only trusted internal work clears identity. */
internal object AudioIdentityBoundary {
    fun <T> open(validate: () -> Unit, clear: () -> Long, restore: (Long) -> Unit, open: () -> T, failed: () -> Unit = {}): T {
        validate()
        val token = clear()
        return try { open() } catch(e: Exception) { failed();throw e } finally { restore(token) }
    }
}
