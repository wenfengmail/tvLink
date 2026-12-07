package dev.tvlink.receiver

import android.app.Activity
import android.os.Bundle
import android.widget.TextView
import java.io.File

/** Visible, explicit debug diagnostic; no production session or hidden task query. */
class AacIsolationActivity : Activity() {
    private var harness: AacIsolationHarness?=null
    private var started=false
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if(!BuildConfig.DEBUG || state!=null) { finish();return }
        val token=intent.getStringExtra("token")
        if(!lease.claim(File(filesDir,"aac-isolation/claims"),token)) { finish();return }
        setContentView(TextView(this).apply { text="tvLink Debug · 合成 AAC 本机解码 10 秒\n无网络、采集、播放或视频；仅诊断，自动结束。" })
        try {
            val fixture=assets.open("aac-isolation/sine10s.au").use { it.readBytes() }
            harness=AacIsolationHarness(File(filesDir,"aac-isolation/runs/$token"),AacIsolationPolicy.unpack(fixture),lease) { runOnUiThread { finish() } }
        } catch(e: Exception) { lease.acknowledge(true,0);finish() }
    }
    override fun onResume() { super.onResume();if(!started) {started=true;harness?.start()} }
    override fun onStop() { harness?.cancel();super.onStop() }
    companion object { internal val lease=AacIsolationLease() }
}
