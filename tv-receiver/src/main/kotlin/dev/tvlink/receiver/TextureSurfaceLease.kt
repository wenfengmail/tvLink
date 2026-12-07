package dev.tvlink.receiver

import java.util.IdentityHashMap

/** Optional lifecycle oracle. No decoder strategy or per-frame work. */
class TextureSurfaceLease {
    private class Owner(val surface: Any) {
        var retired = false
        var completion: (() -> Unit)? = null
    }
    private data class Attachment(val owner: Owner, val request: Long, val generation: Long)
    private val owners = IdentityHashMap<Any, Owner>()
    private val decoders = IdentityHashMap<Any, Attachment>()
    @Synchronized fun register(surface: Any) { check(!owners.containsKey(surface)); owners[surface] = Owner(surface) }
    @Synchronized fun attachAttempt(surface: Any, decoder: Any, request: Long, generation: Long): Boolean {
        val owner = owners[surface] ?: return false
        if (owner.retired || decoders.containsKey(decoder)) return false
        decoders[decoder] = Attachment(owner, request, generation)
        return true
    }
    @Synchronized fun hasLeases(): Boolean = decoders.isNotEmpty()
    fun released(decoder: Any, success: Boolean) {
        val completion = synchronized(this) {
            if (!success) return
            val attachment = decoders.remove(decoder) ?: return
            complete(attachment.owner)
        }
        completion?.invoke()
    }
    fun retire(surface: Any, completion: () -> Unit) {
        val ready = synchronized(this) {
            val owner = owners[surface] ?: return
            if (owner.retired) return
            owner.retired = true
            owner.completion = completion
            complete(owner)
        }
        ready?.invoke()
    }
    private fun complete(owner: Owner): (() -> Unit)? {
        if (!owner.retired || decoders.values.any { it.owner === owner }) return null
        owners.remove(owner.surface)
        return owner.completion.also { owner.completion = null }
    }
}

object TextureAdmission {
    const val EXTRA = "dev.tvlink.debug.TV_TEXTURE_VIEW"
    const val WIDTH = 1920
    const val HEIGHT = 1080
    fun allowed(debugBuild: Boolean, explicit: Boolean, freshClaim: Boolean, paired: Boolean) =
        debugBuild && explicit && freshClaim && paired
}
