package dev.tvlink.protocol

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.TimeUnit

/** Durable HDMI and link diagnostic quotas; no reuse after cancellation. */
class HdmiCapture private constructor(val profile: Profile, val directory: File) {
    enum class Profile(val nameOnDisk: String, val seconds: Long, val rounds: Int) {
        COMPARISON("hdmi-comparison", 45, 1), SUSTAINED("hdmi-sustained", 88, 2),
        LINK("link-1-ring", 35, 1), PHONE_WIRED("phone-wired-1", 45, 1);
        val spanNs get() = TimeUnit.SECONDS.toNanos(seconds)
    }

    data class Selection(val capture: HdmiCapture?)
    data class Round(val request: Long, val directory: File)

    private var newest = 0L
    private var active: Round? = null

    @Synchronized fun reserve(request: Long): Round? {
        if (active != null || request <= newest) return null
        val slot = (1..profile.rounds).firstOrNull { !directory.resolve("media-$it").present() } ?: return null
        if (!directory.resolve("armed-$slot").realDirectory()) return null
        val path = directory.resolve("media-$slot")
        if (!path.mkdir()) return null
        newest = request
        return Round(request, path).also { active = it }
    }

    @Synchronized fun directoryFor(request: Long): File? = active?.takeIf { it.request == request }?.directory

    @Synchronized fun cancel(request: Long): Boolean {
        if (active?.request != request) return false
        active = null
        return true
    }

    companion object {
        @Synchronized fun claim(root: File, legacyPair: Boolean = true, wiredPair: Boolean = false): Selection? {
            val wiredBase = root.resolve("probe013")
            if (wiredPair || wiredBase.present()) {
                val slot = wiredBase.resolve(Profile.PHONE_WIRED.nameOnDisk)
                val selected = wiredBase.realDirectory() && slot.realDirectory() && slot.resolve("selected").realDirectory()
                // Even a malformed or already spent selection must never fall through to a legacy slot.
                val fresh = selected && (1..Profile.PHONE_WIRED.rounds).none {
                    slot.resolve("armed-$it").present() || slot.resolve("media-$it").present()
                }
                return Selection(if (fresh && slot.resolve("claimed").mkdir()) HdmiCapture(Profile.PHONE_WIRED, slot) else null)
            }
            if (!legacyPair) return null
            val link = root.resolve("probe012/${Profile.LINK.nameOnDisk}")
            val rejected = link.parentFile.resolve("link-1")
            if (link.parentFile.realDirectory() && rejected.realDirectory() &&
                (rejected.resolve("armed-1").present() || rejected.resolve("media-1").present())) return Selection(null)
            if (link.parentFile.realDirectory() && link.realDirectory() && link.resolve("selected").realDirectory()) {
                // An explicit link selection fails closed after the one durable claim; don't fall back to old quotas.
                return Selection(if (link.resolve("claimed").mkdir()) HdmiCapture(Profile.LINK, link) else null)
            }
            val base = root.resolve("probe011")
            if (!base.present()) return null
            if (!base.realDirectory()) return Selection(null)
            val pending = listOf(Profile.COMPARISON, Profile.SUSTAINED).filter {
                val directory = base.resolve(it.nameOnDisk)
                directory.realDirectory() && directory.resolve("selected").realDirectory() &&
                    !directory.resolve("claimed").present()
            }
            if (pending.isEmpty()) return null
            val profile = pending.singleOrNull() ?: return Selection(null)
            // The runner creates this marker only after reviewing both complete comparison exports.
            if (profile == Profile.SUSTAINED &&
                (!base.resolve("comparison-ok").realDirectory() ||
                    !base.resolve("hdmi-comparison/media-1/counts.json").let { Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) })) {
                return Selection(null)
            }
            val directory = base.resolve(profile.nameOnDisk)
            return Selection(if (directory.resolve("claimed").mkdir()) HdmiCapture(profile, directory) else null)
        }

        private fun File.present() = Files.exists(toPath(), NOFOLLOW_LINKS)
        private fun File.realDirectory() = Files.isDirectory(toPath(), NOFOLLOW_LINKS)
    }
}
