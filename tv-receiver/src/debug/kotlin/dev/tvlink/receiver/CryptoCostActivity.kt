package dev.tvlink.receiver

import android.content.Intent
import android.content.ComponentName
import android.app.ActivityManager
import android.os.Bundle
import android.os.Debug
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import java.io.File

/** No PairViewModel or product engine is created. Main must independently verify CLOSED/NONE. */
class CryptoCostActivity: ComponentActivity() {
    private var run: CryptoCostRun?=null
    private var worker: Thread?=null
    private var launched=false
    private var restored=false
    @Volatile private var claimed=false
    private var journal: CryptoAdmissionJournal?=null
    private val gate=CryptoAdmissionGate()
    private val executed=java.util.concurrent.atomic.AtomicBoolean()
    private fun snapshot(): CryptoAdmissionSnapshot {
        val self=ComponentName(this,CryptoCostActivity::class.java)
        fun component(value: ComponentName?)=when(value) {
            null -> CryptoComponent.NULL
            self -> CryptoComponent.SELF
            else -> CryptoComponent.NONSELF
        }
        val query=CryptoTaskCompat.query {
            getSystemService(ActivityManager::class.java).appTasks.map {
                val t=it.taskInfo
                CryptoTaskMetadata(CryptoTaskCompat.readTaskId(android.os.Build.VERSION.SDK_INT,t)==taskId,
                    t.numActivities,component(t.baseActivity),component(t.topActivity))
            }
        }
        return CryptoAdmissionSnapshot(BuildConfig.DEBUG,restored,!launched,query.tasks,gate.resumeCount,query.failure)
    }
    private fun record(stage: String, reason: String, observed: CryptoAdmissionSnapshot=snapshot()): Boolean=runCatching {
        checkNotNull(journal).record(stage,observed.copy(resumeCount=gate.resumeCount),reason,claimed,executed.get())
    }.isSuccess
    private fun reject(stage: String, reason: String, observed: CryptoAdmissionSnapshot=snapshot()) {
        record(stage,reason,observed);gate.stop();run?.cancel();worker?.interrupt();finish()
    }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        restored=state!=null
        journal=runCatching { CryptoAdmissionJournal(File(filesDir,"crypto-cost/admissions")) }.getOrNull()
        if(!record("CREATE","WAIT_RESUME")) { finish();return }
        if(!BuildConfig.DEBUG || restored) { reject("CREATE_REJECT",if(restored) "RESTORED" else "NOT_DEBUG");return }
        val consumed=runCatching {
            checkNotNull(journal).consumeToken(File(filesDir,"crypto-cost/tokens"),intent.getStringExtra("token"))
        }.getOrDefault(false)
        if(!consumed) { reject("CREATE_REJECT","TOKEN_INVALID_OR_OLD");return }
        setContentView(TextView(this).apply { text="等待本机诊断入口检查" })
    }
    override fun onResume() {
        super.onResume()
        if(isFinishing)return
        val observed=snapshot()
        val reason=gate.resume(observed)
        if(reason!=null) { reject("RESUME_REJECT",reason,observed);return }
        val dir=lease.claim(File(filesDir,"crypto-cost/runs"),intent.getStringExtra("token"))
        if(dir==null) { reject("RESUME_REJECT","LEASE_UNAVAILABLE",observed);return }
        claimed=true
        if(!record("RESUME","ADMITTED",observed)) { gate.stop();lease.release(true);claimed=false;finish();return }
        showIdle(dir)
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        reject("NEW_INTENT","DUPLICATE_ENTRY")
    }
    private fun showIdle(dir: File) {
        setContentView(LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL
            addView(TextView(this@CryptoCostActivity).apply { text="等待连接 · 本机合成 AEAD 成本诊断（非投屏验收）" })
            if(!launched)addView(Button(this@CryptoCostActivity).apply {
                text="开始一次 A/B/A/B"
                setOnClickListener {
                    val observed=snapshot()
                    val reason=gate.start(observed)
                    if(reason!=null) { reject("START_REJECT",reason,observed);return@setOnClickListener }
                    if(!record("START","START_ACCEPTED",observed)) { gate.stop();finish();return@setOnClickListener }
                    launched=true;isEnabled=false
                    val experiment=CryptoCostRun(object: CryptoCostMeter {
                        override fun cpu()=Debug.threadCpuTimeNanos()
                        // Android allocation counters are deprecated/global: explicitly unmeasured.
                    });run=experiment
                    val owner=Thread({ executed.set(true);experiment.execute() },"crypto-cost-owner")
                    worker=owner;owner.start()
                    Thread({
                        val w=owner
                        w.join(60_000)
                        if(w.isAlive) { experiment.cancel();w.interrupt();w.join(1000) }
                        val joined=!w.isAlive
                        val sealed=if(joined)runCatching { experiment.seal(dir,true) }.isSuccess else false
                        if(!joined || !sealed)runCatching {
                            File(dir,"unavailable.json").writeText("{\"joined\":$joined,\"sealed\":$sealed,\"reason\":\"unavailable\"}\n")
                        }
                        lease.release(joined && sealed)
                        if(joined && sealed)claimed=false
                        runOnUiThread { if(!isFinishing) { record("COMPLETE",if(joined && sealed) "SEALED" else "UNAVAILABLE");showIdle(dir) } }
                    },"crypto-cost-stop-join").start()
                }
            })
        })
    }
    override fun onStop() {
        record("STOP",if(executed.get()) "CANCEL_OR_COMPLETED" else "NO_PROBE_STOPPED")
        gate.stop();run?.cancel();worker?.interrupt()
        if(claimed && worker==null) { lease.release(true);claimed=false }
        super.onStop()
    }
    companion object { private val lease=CryptoCostLease() }
}
