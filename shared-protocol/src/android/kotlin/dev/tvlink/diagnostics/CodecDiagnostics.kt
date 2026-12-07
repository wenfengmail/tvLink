package dev.tvlink.diagnostics

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import androidx.compose.runtime.mutableStateListOf
import androidx.lifecycle.ViewModel

const val WIDTH = 1920
const val HEIGHT = 1080
const val FPS = 60
const val AVC = "video/avc"
const val HEVC = "video/hevc"

class DiagnosticLog : ViewModel() {
    val lines = mutableStateListOf<String>()

    fun append(line: String) {
        Log.i("TvLinkEnv", line)
        if (lines.size >= 100) lines.removeAt(0)
        lines.add(line)
    }
}

data class CodecCandidate(
    val name: String,
    val mime: String,
    val widthHeightRate: Boolean?,
    val surfaceColor: Boolean?,
    val hardware: Boolean?,
)

fun listCodecs(encoder: Boolean, emit: (String) -> Unit): List<CodecCandidate> =
    MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.asSequence()
        .filter { it.isEncoder == encoder && (Build.VERSION.SDK_INT < 29 || !it.isAlias) }
        .flatMap { info ->
            info.supportedTypes.asSequence().filter { it == AVC || it == HEVC }.map { mime ->
                val caps = runCatching { info.getCapabilitiesForType(mime) }
                val video = caps.getOrNull()?.videoCapabilities
                val colors = caps.getOrNull()?.colorFormats
                val candidate = CodecCandidate(
                    info.name, mime,
                    runCatching { video?.areSizeAndRateSupported(WIDTH, HEIGHT, FPS.toDouble()) }.getOrNull(),
                    colors?.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface),
                    if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated else null,
                )
                val path = candidate.hardware?.toString() ?: "unknown_api_${Build.VERSION.SDK_INT}"
                emit("inventory encoder=$encoder mime=$mime name=${info.name} hardware=$path " +
                    "claims1080p60=${candidate.widthHeightRate} surfaceColor=${candidate.surfaceColor} " +
                    "colors=${colors?.joinToString { it.toString(16) }}" +
                    (caps.exceptionOrNull()?.let { " error=${it.javaClass.simpleName}" } ?: ""))
                candidate
            }
        }.toList()
        .sortedWith(compareByDescending<CodecCandidate> { it.hardware == true }
            .thenByDescending { it.widthHeightRate == true })

fun encoderFormat(mime: String): MediaFormat = MediaFormat.createVideoFormat(mime, WIDTH, HEIGHT).apply {
    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
    setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
    setInteger(MediaFormat.KEY_PRIORITY, 0)
    setInteger(MediaFormat.KEY_BIT_RATE, 8_000_000)
    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
}
