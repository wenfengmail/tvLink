package dev.tvlink.protocol

/** Presentation only. Request/generation and sticky failure gates remain with the caller. */
object PhoneAudioStatusText {
    private val udpStates = setOf("INITIALIZING_PLAYBACK", "PLAYBACK_HEAD_ADVANCING_UNVERIFIED_AUDIBLE",
        "CAPTURE_SAMPLES_SENT_PHONE_ALSO_PLAYS", "SILENT_SAMPLES_SENT", "NEGOTIATED_AUDIBLE_UNVERIFIED")
    fun format(status: String): String {
        if (status.startsWith("DEBUG_AAC_")) return format(status.removePrefix("DEBUG_AAC_")) + "〔Debug AAC / 有损192k / 实际出声待确认〕"
        val stripped = status.removePrefix("DEBUG_UDP_")
        val udp = status.startsWith("DEBUG_UDP_") && stripped in udpStates
        val value = if (udp) stripped else status
        val text = when {
            value == "OFF_VIDEO_GENERATION_CHANGED" -> "视频恢复后已关闭，下次会话可重新开启"
            value.startsWith("OFF") -> "关闭"
            value.startsWith("UNSUPPORTED") -> "设备暂不支持"
            value.startsWith("FAILED") -> "失败，当前已静音"
            value == "PLAYBACK_HEAD_ADVANCING_UNVERIFIED_AUDIBLE" -> "电视播放头前进（实际出声待确认；手机也播放）"
            value == "CAPTURE_SAMPLES_SENT_PHONE_ALSO_PLAYS" -> "已发送声音，等待电视播放确认（手机也播放）"
            value == "SILENT_SAMPLES_SENT" -> "尚未检测到目标应用声音"
            value == "NEGOTIATED_AUDIBLE_UNVERIFIED" -> "音频传输已协商，等待采样与播放确认（实际出声待确认）"
            else -> "正在初始化（手机也播放）"
        }
        return text + if (udp) "〔Debug UDP〕" else ""
    }
}
