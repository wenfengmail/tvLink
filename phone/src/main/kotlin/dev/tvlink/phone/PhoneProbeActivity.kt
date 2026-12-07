package dev.tvlink.phone

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import dev.tvlink.diagnostics.SessionDebug
import dev.tvlink.protocol.Control
import dev.tvlink.protocol.ProbeUiState
import dev.tvlink.protocol.SecureLink
import dev.tvlink.protocol.TargetInput
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

class PhoneProbeActivity : Activity() {
    private var paired: dev.tvlink.pair.PairedConnection.Connection? = null
    private var product = false
    private val pendingHeartbeat=java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
    private lateinit var open: Button
    private lateinit var status: TextView
    private lateinit var audioStatus: TextView
    private var sourcePick: Button? = null
    private lateinit var pick: Button
    private lateinit var connect: Button
    private lateinit var back: Button
    private lateinit var end: Button
    private lateinit var wall: Button
    private lateinit var pad: TextView
    private val uiState = ProbeUiState()
    private var endClosing = false
    private var touch: Triple<PhoneProbeSession, Long, Long>? = null
    private var shell: IShellDiagnostics? = null
    private var session: PhoneProbeSession? = null
    private var selection: AppCard? = null
    private var selectionEligible = false
    private var bound = false
    private var serviceGeneration = 0L
    private var debug: SessionDebug? = null
    private var debugTokenRejected = false
    private var destroyed = false
    private val owner = Binder()
    private val args by lazy { Shizuku.UserServiceArgs(ComponentName(this, ShellDiagnostics::class.java))
        .version(if (BuildConfig.DEBUG) 10 else 8).tag("probe001").processNameSuffix("target").daemon(false) }
    private val received = Shizuku.OnBinderReceivedListener { bind() }
    private val dead = Shizuku.OnBinderDeadListener { runOnUiThread {
        session?.close()
        serviceGeneration++
        shell = null
        selectionEligible = false
        bound = false
        if (!destroyed) { status.text = "Shizuku 已断开"; updateButtons() }
    } }
    private val permission = Shizuku.OnRequestPermissionResultListener { _, _ -> bind() }
    private val service = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val remote = IShellDiagnostics.Stub.asInterface(binder)
            val generation = ++serviceGeneration
            Thread({
                val result = runCatching {
                    val uid = remote.runtimeUid()
                    check(uid == 2000) { "UserService UID=$uid" }
                    remote.probeRuntime(owner)
                }
                runOnUiThread {
                    if (destroyed || generation != serviceGeneration || !binder.isBinderAlive ||
                        !Shizuku.pingBinder() || session != null) return@runOnUiThread
                    result.onSuccess {
                        shell = remote
                        Log.i("TvLinkProbe", "userService runtime ready $it")
                        status.text = if(product) "已连接电视，请选择手机应用。" else "Shell 独立 Display 预检完成。请选择非私密测试应用。"
                    }.onFailure {
                        Log.w("TvLinkProbe", "userService runtime failed ${it.javaClass.simpleName}: ${it.message}")
                        status.text = "Shell 独立 Display 预检失败：${it.message}"
                    }
                    updateButtons()
                }
            }, "tvlink-shell-probe").start()
        }
        override fun onServiceDisconnected(name: ComponentName) { dead.onBinderDead() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        paired=dev.tvlink.pair.PairedConnection.take()
        product=paired != null
        if(product) pendingHeartbeat.scheduleAtFixedRate({
            paired?.let { connection -> runCatching { connection.link.write(SecureLink.Type.PING) }.onFailure { connection.link.close();runOnUiThread { finish() } } }
        },0,1,java.util.concurrent.TimeUnit.SECONDS)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(-1) }
        container.setOnApplyWindowInsetsListener { v, insets ->
            v.setPadding(0,insets.systemWindowInsetTop,0,insets.systemWindowInsetBottom);insets
        }
        status = TextView(this).apply { text = "等待已授权的 Shizuku"; textSize = 17f }
        audioStatus=TextView(this).apply { text="媒体声音：关闭";textSize=14f }
        runCatching { SessionDebug.claim(applicationContext, intent, BuildConfig.DEBUG) }
            .onSuccess { debug = it }.onFailure { debugTokenRejected = true }
        val ip = EditText(this).apply { hint = "电视局域网 IP"; setSingleLine() }
        val code = EditText(this).apply {
            hint = "电视屏幕上的一次性 32 位配对码"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            transformationMethod = PasswordTransformationMethod.getInstance()
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            imeOptions = imeOptions or android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
        pick = Button(this).apply { text = "选一个公开测试应用"; setOnClickListener { selectApp() } }
        connect = Button(this).apply {
            text = "确认目标并连接电视"
            setOnClickListener {
                if (session != null || debugTokenRejected) return@setOnClickListener
                val remote = shell ?: return@setOnClickListener
                val app = selection?.takeIf { selectionEligible } ?: return@setOnClickListener
                val address = ip.text.toString().trim()
                if (address.split('.').let { parts -> parts.size != 4 || parts.any { (it.toIntOrNull() ?: -1) !in 0..255 } }) {
                    status.text = "请输入电视 IPv4 地址"
                    return@setOnClickListener
                }
                val secret = runCatching { SecureLink.parseCode(code.text.toString()) }.getOrElse {
                    status.text = "请输入电视显示的 32 位配对码"
                    return@setOnClickListener
                }
                code.text.clear()
                startSession(remote, app, address, secret)
            }
        }
        open=Button(this).apply { text="打开所选应用";setOnClickListener { session?.launchFromPhone() } }
        back = Button(this).apply {
            text = "目标返回"
            setOnClickListener { uiState.inputRequest?.let { session?.input(TargetInput(Control.BACK), it) } }
        }
        end = Button(this).apply {
            text = "结束连接"
            setOnClickListener { AlertDialog.Builder(this@PhoneProbeActivity).setTitle("结束连接？")
                .setNegativeButton("继续",null).setPositiveButton("结束") { _,_ -> endClosing = true; session?.endSession() ?: finish() }.show() }
        }
        wall = Button(this).apply {
            text = "返回电视应用墙"
            setOnClickListener { session?.returnToWall(uiState.request) }
        }
        val authorize = Button(this).apply {
            text = "仅在未授权时申请 Shizuku"
            setOnClickListener {
                if (Shizuku.pingBinder() && Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) Shizuku.requestPermission(12)
                else bind()
            }
        }
        pad = TextView(this).apply {
            text = "独立画面触摸板（点击、拖动）"
            gravity = android.view.Gravity.CENTER
            setBackgroundColor(0xff247cc0.toInt()); setTextColor(-1)
        }
        pad.setOnTouchListener { view, event ->
            val id = uiState.inputRequest ?: return@setOnTouchListener false
            val x = (event.x / view.width.coerceAtLeast(1)).coerceIn(0f, 1f)
            val y = (event.y / view.height.coerceAtLeast(1)).coerceIn(0f, 1f)
            fun send(kind: Control) { touch?.let { (active, request, generation) -> active.input(TargetInput(kind, x, y), request, generation) } }
            if (event.pointerCount > 1) {
                send(Control.CANCEL)
                touch = null
                return@setOnTouchListener true
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touch = session?.takeIf { it.inputRequest() == id }?.let { active -> active.inputGeneration()?.let { Triple(active, id, it) } }
                    send(Control.DOWN)
                }
                MotionEvent.ACTION_MOVE -> send(Control.MOVE)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    send(if (event.actionMasked == MotionEvent.ACTION_UP) Control.UP else Control.CANCEL)
                    touch = null
                }
            }
            true
        }
        (if(product) listOf(status,authorize,pick,open,back,wall,end) else listOf(status, authorize, pick, ip, code, connect, back, wall, end)).forEach(container::addView)
        container.addView(audioStatus)
        container.addView(pad, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(container)
        Shizuku.addBinderDeadListener(dead)
        Shizuku.addRequestPermissionResultListener(permission)
        Shizuku.addBinderReceivedListenerSticky(received)
        if (BuildConfig.DEBUG) {
            sourcePick = Button(this).apply {
                text = "原生1080p60链路测试源"
                setOnClickListener { selectApp(nativeSource = true) }
            }.also { container.addView(it, 2) }
        }
        updateButtons()
        if (debugTokenRejected) status.text = "Debug 运行标识无效或已使用"
    }

    private fun shellAuthorized() = runCatching { Shizuku.pingBinder() &&
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED && Shizuku.getUid() == 2000 }.getOrDefault(false)

    private fun bind() {
        if (destroyed || bound || !Shizuku.pingBinder()) return
        if (!shellAuthorized()) { status.text = "需要用户主动授权 Shizuku，非 Shell 模式不支持"; return }
        bound = true
        runCatching { Shizuku.bindUserService(args, service) }.onFailure {
            bound = false
            status.text = "UserService 绑定失败：${it.javaClass.simpleName}"
        }
    }

    private fun updateButtons() {
        pick.isEnabled = shell != null && session == null && !debugTokenRejected
        sourcePick?.isEnabled = BuildConfig.DEBUG && pick.isEnabled && product
        connect.isEnabled = pick.isEnabled && selectionEligible
        open.isEnabled=session != null && uiState.inputRequest == null
        val active = uiState.inputRequest != null && session?.inputRequest() == uiState.inputRequest
        back.isEnabled = active
        end.isEnabled = session != null
        wall.isEnabled = session != null && uiState.request > 0
        pad.isEnabled = active
        if (!active) touch = null
    }

    private data class AppCard(val component: String, val name: String, val icon: ByteArray, val nativeSource: Boolean = false)

    private fun selectApp(nativeSource: Boolean = false) {
        if (nativeSource && (!BuildConfig.DEBUG || !product)) return
        val filter = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = packageManager.queryIntentActivities(filter, 0)
            .filter { if (nativeSource) it.activityInfo.packageName == DebugSourcePolicy.PACKAGE &&
                it.activityInfo.name == DebugSourcePolicy.ACTIVITY else packageManager.resolveSessionLaunch(it.activityInfo) != null }
            .sortedBy { it.loadLabel(packageManager).toString() }
        if (nativeSource && apps.size != 1) { status.text = "未找到唯一项目测源入口，请由 Main 核验候选安装。"; return }
        AlertDialog.Builder(this).setTitle(if(nativeSource) "原生1080p60链路测试源（不计第三方验收）" else if(product) "选择手机应用" else "仅选择公开测试场景；不要选择私人、账号或受保护内容")
            .setItems(apps.map { it.loadLabel(packageManager).toString() }.toTypedArray()) { _, index ->
                val app = apps[index]
                val name = if (nativeSource) "原生1080p60链路测试源" else app.loadLabel(packageManager).toString().take(80)
                val icon = app.loadIcon(packageManager)
                val bitmap = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888)
                icon.setBounds(0, 0, 80, 80)
                icon.draw(Canvas(bitmap))
                val bytes = ByteArrayOutputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out); out.toByteArray() }
                bitmap.recycle()
                val selected = AppCard(ComponentName(app.activityInfo.packageName, app.activityInfo.name).flattenToString(), name, bytes, nativeSource)
                val remote = shell ?: return@setItems
                selection = selected
                selectionEligible = false
                pick.text = "目标：$name"
                status.text = "正在检查此入口和现有任务…"
                updateButtons()
                Thread({
                    val eligible = runCatching { if (selected.nativeSource) remote.sourceEligible() else remote.launchEligible(selected.component) }.getOrDefault(false)
                    runOnUiThread {
                        if (destroyed || selection !== selected || shell !== remote) return@runOnUiThread
                        selectionEligible = eligible
                        status.text = if (eligible) if(product) "入口预检通过，正在准备应用墙。" else "入口预检通过。请输入电视上的一次性配对码。"
                            else "此入口不符合专属任务要求。请选择其他公开应用。"
                        updateButtons()
                        if(product && eligible && paired != null) startSession(remote,selected,"",ByteArray(16))
                    }
                }, "tvlink-target-eligibility").start()
            }.show()
    }

    private fun startSession(remote: IShellDiagnostics, app: AppCard, address: String, code: ByteArray) {
        val label = app.name.toByteArray()
        val card = ByteBuffer.allocate(5 + label.size + app.icon.size)
            .put(1.toByte()).putInt(label.size).put(label).put(app.icon).array()
        if (!shellAuthorized()) { code.fill(0); return }
        val evidence = debug
        if (evidence != null) debugTokenRejected = true
        lateinit var starting: PhoneProbeSession
        android.util.Log.i("TvLinkAudio","stage=11 mediaRequested=${if(product && intent.getBooleanExtra("tvlink_media_audio",false)) 1 else 0} fixtureExplicit=${if(BuildConfig.DEBUG && intent.getBooleanExtra("tvlink_debug_audio_fixture",false)) 1 else 0} serviceRevision=9")
        starting = PhoneProbeSession(remote, app.component, card, { event -> runOnUiThread {
            if (!destroyed) applySessionEvent(starting, event)
        } }, { reason -> runOnUiThread {
            if (uiState.disconnect(starting)) {
                session = null
                if (!destroyed) {
                    status.text = reason ?: "已断开。可重新配对。"
                    updateButtons()
                    if(product || endClosing) finish()
                }
            }
        } }, context = applicationContext, debug = evidence, authorized = ::shellAuthorized, paired = paired, nativeSource = app.nativeSource, audioEnabled = product && intent.getBooleanExtra("tvlink_media_audio",false), debugAudioFixture = BuildConfig.DEBUG && intent.getBooleanExtra("tvlink_debug_audio_fixture",false))
        uiState.connect(starting)
        session = starting
        status.text = if(product) "正在准备应用墙" else "正在连接并验证电视"
        updateButtons()
        pendingHeartbeat.shutdownNow()
        paired=null
        starting.connect(address, code)
    }

    private fun applySessionEvent(owner: PhoneProbeSession, event: PhoneProbeSession.Event) {
        val text = when (event) {
            is PhoneProbeSession.Event.Audio -> {
                if(session === owner && owner.audioStatusCurrent(event.request,event.generation)) audioStatus.text="媒体声音："+dev.tvlink.protocol.PhoneAudioStatusText.format(event.status)
                null
            }
            PhoneProbeSession.Event.Authenticated -> if (uiState.authenticated(owner)) "已认证。请在电视选择已确认的应用。" else null
            is PhoneProbeSession.Event.Starting -> if (uiState.start(owner, event.request)) if(product) "正在打开应用…" else "等待电视回执当前目标首帧；触摸板尚未启用。" else null
            is PhoneProbeSession.Event.Recovering -> if (session === owner && owner.isRecovering(event.request)) {
                touch = null
                "连接中断，正在恢复当前应用…"
            } else null
            is PhoneProbeSession.Event.Active -> if (owner.inputRequest() == event.request && (uiState.ready(owner, event.request) || uiState.inputRequest == event.request)) {
                if(product) "已连接 · 触摸板" else "电视已回执首帧软件可呈现；触摸板已启用。"
            } else null
            is PhoneProbeSession.Event.Exiting -> if (uiState.exiting(owner, event.request)) "目标正在退出。" else null
            is PhoneProbeSession.Event.Wall -> if (uiState.returned(owner, event.request)) {
                audioStatus.text="媒体声音：关闭"
                if (event.error == null) "目标已结束；配对连接仍在线。" else "目标失败；配对连接仍在线：${event.error}"
            } else null
        } ?: return
        status.text = text
        updateButtons()
    }

    override fun onPause() {
        touch?.let { (owner, request, generation) -> owner.input(TargetInput(Control.CANCEL), request, generation) }
        touch = null
        super.onPause()
    }

    override fun onDestroy() {
        destroyed = true
        pendingHeartbeat.shutdownNow()
        session?.close(); paired?.link?.close();paired=null
        Shizuku.removeBinderReceivedListener(received)
        debug?.end("activity_destroyed")
        Shizuku.removeBinderDeadListener(dead)
        Shizuku.removeRequestPermissionResultListener(permission)
        if (bound) runCatching { Shizuku.unbindUserService(args, service, true) }
        super.onDestroy()
    }
}
