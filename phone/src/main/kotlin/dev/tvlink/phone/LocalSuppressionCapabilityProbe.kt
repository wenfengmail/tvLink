package dev.tvlink.phone

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build

/** One bounded read on a dedicated Debug worker; never mutates any player. */
internal object LocalSuppressionCapabilityProbe {
    fun observe(context: Context, targetUid: Int): String {
        val summary = AudioClassification.Summary()
        fun unknown(): String { summary.complete = false; return summary.render(false, null) }
        if (Build.VERSION.SDK_INT != 36 || targetUid < 10000) return unknown()
        val type = runCatching { Class.forName("android.media.AudioPlaybackConfiguration") }.getOrNull() ?: return unknown()
        fun read(player: Any, name: String): Any? = runCatching { type.getMethod(name).invoke(player) }.getOrNull()
        val returnsId = runCatching {
            Class.forName("android.media.PlayerProxy").getMethod("applyVolumeShaper",
                Class.forName("android.media.VolumeShaper\$Configuration"),
                Class.forName("android.media.VolumeShaper\$Operation")).returnType == Int::class.javaPrimitiveType
        }.getOrNull()
        val configurations = runCatching {
            AudioManager::class.java.getMethod("getActivePlaybackConfigurations")
                .invoke(context.getSystemService(AudioManager::class.java)) as List<*>
        }.getOrNull() ?: return unknown()
        for (player in configurations.take(256)) {
            if(player == null) { summary.complete = false; continue }
            val uid = read(player, "getClientUid") as? Int
            // An anonymized UID cannot establish that the target has no players.
            if(uid == null || uid < 0) { summary.complete = false; continue }
            if(uid != targetUid) continue
            val attributes = read(player, "getAudioAttributes") as? AudioAttributes
            val usage = runCatching { attributes?.usage }.getOrNull()
            val policy = runCatching { attributes?.allowedCapturePolicy }.getOrNull()?.takeIf { it in 1..3 }
            // A null proxy is a known refusal; a failed getter is unknown.
            val proxy = runCatching { type.getMethod("getPlayerProxy").invoke(player) != null }.getOrNull()
            summary.add(AudioClassification.Player(
                AudioClassification.tri((read(player, "getPlayerInterfaceId") as? Int)?.let { it > 0 }),
                AudioClassification.tri(read(player, "isActive") as? Boolean),
                AudioClassification.tri(usage?.let { it in setOf(0, 1, 14) }), policy,
                AudioClassification.tri(proxy)))
        }
        return summary.render(configurations.size > 256, returnsId)
    }
}
