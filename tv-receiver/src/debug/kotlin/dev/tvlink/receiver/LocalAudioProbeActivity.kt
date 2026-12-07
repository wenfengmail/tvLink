package dev.tvlink.receiver

import android.app.Activity
import android.os.Bundle
import android.widget.TextView
import java.io.File

/** Explicit debug synthetic audio, no sockets, capture or production player. */
class LocalAudioProbeActivity : Activity() {
    private var harness: LocalAudioHarness?=null
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if(!BuildConfig.DEBUG || state!=null) { finish();return }
        val token=intent.getStringExtra("token")
        val variant=lease.claim(File(filesDir,"audio-local/claims"),token,intent.getStringExtra("variant"))
        if(variant==null) { finish();return }
        setContentView(TextView(this).apply { text="tvLink 自制本机音频诊断 · ${variant.name} · 自动停止（非投屏验收）" })
        try {
            val base=File(filesDir,"audio-local/runs");check(base.mkdirs() || base.isDirectory)
            harness=LocalAudioHarness(File(base,token!!),variant) { runOnUiThread { finish() } }.also { it.start() }
        } catch(e: Exception) { lease.release();finish() }
    }
    override fun onStop() { harness?.stop();super.onStop() }
    companion object { internal val lease=LocalAudioLease() }
}
