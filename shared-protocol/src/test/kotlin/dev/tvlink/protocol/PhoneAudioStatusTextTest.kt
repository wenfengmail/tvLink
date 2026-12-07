package dev.tvlink.protocol
import org.junit.Assert.*
import org.junit.Test
class PhoneAudioStatusTextTest {
    @Test fun unsampled() { assertEquals("尚未检测到目标应用声音〔Debug UDP〕",PhoneAudioStatusText.format("DEBUG_UDP_SILENT_SAMPLES_SENT")) }
    @Test fun sending() { assertTrue(PhoneAudioStatusText.format("DEBUG_UDP_CAPTURE_SAMPLES_SENT_PHONE_ALSO_PLAYS").startsWith("已发送声音")) }
    @Test fun playheadIsNotAudible() { val s=PhoneAudioStatusText.format("DEBUG_UDP_PLAYBACK_HEAD_ADVANCING_UNVERIFIED_AUDIBLE");assertTrue(s.contains("播放头前进"));assertTrue(s.contains("实际出声待确认"));assertTrue(s.contains("Debug UDP")) }
    @Test fun failureNotPromoted() { assertEquals("失败，当前已静音",PhoneAudioStatusText.format("FAILED_UDP_RECEIVE")) }
    @Test fun initializationAndNegotiation() { assertTrue(PhoneAudioStatusText.format("DEBUG_UDP_INITIALIZING_PLAYBACK").contains("Debug UDP"));assertTrue(PhoneAudioStatusText.format("DEBUG_UDP_NEGOTIATED_AUDIBLE_UNVERIFIED").contains("等待采样")) }
    @Test fun unknownPrefixNotStripped() { assertEquals("正在初始化（手机也播放）",PhoneAudioStatusText.format("DEBUG_UDP_FAILED_UNKNOWN")) }
    @Test fun oldStateGateRemainsSticky() {
        val gate=AudioStatusGate();assertTrue(gate.accept(1,1,"FAILED_RECEIVE"));assertFalse(gate.accept(1,1,"DEBUG_UDP_PLAYBACK_HEAD_ADVANCING_UNVERIFIED_AUDIBLE"));assertFalse(gate.matches(2,1,"FAILED_RECEIVE"));assertFalse(gate.matches(1,2,"FAILED_RECEIVE"))
        assertEquals("视频恢复后已关闭，下次会话可重新开启",PhoneAudioStatusText.format("OFF_VIDEO_GENERATION_CHANGED"))
    }
}
