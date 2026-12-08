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
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.ListView
import android.view.ViewGroup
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
    @Volatile private var serviceGeneration = 0L
    private val reconnect = SourceAppOpsReconnectOncePolicy()
    private val recoveryHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var service: ServiceConnection? = null
    private var serviceBinder: IBinder? = null
    private var serviceDeath: IBinder.DeathRecipient? = null
    private var debug: SessionDebug? = null
    private var debugTokenRejected = false
    @Volatile private var destroyed = false
    private val owner = Binder()
    private val args by lazy { Shizuku.UserServiceArgs(ComponentName(this, ShellDiagnostics::class.java))
        .version(if (BuildConfig.DEBUG) 10 else 8).tag("probe001").processNameSuffix("target").daemon(false) }
    private val received = Shizuku.OnBinderReceivedListener { bind() }
    private val dead = Shizuku.OnBinderDeadListener { runOnUiThread {
        serviceLost(serviceGeneration)
    } }
    private val permission = Shizuku.OnRequestPermissionResultListener { _, _ -> bind() }
    private fun connection(generation: Long, recovery: Boolean, expectedRecord: String? = null) = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (destroyed || generation != serviceGeneration ||
                (recovery && !reconnect.accepts(generation, android.os.SystemClock.elapsedRealtime(), shellAuthorized()))) return
            val remote = IShellDiagnostics.Stub.asInterface(binder)
            if (serviceBinder != null) return
            serviceBinder = binder
            val death = IBinder.DeathRecipient { runOnUiThread { serviceLost(generation) } }
            serviceDeath = death
            if (runCatching { binder.linkToDeath(death, 0) }.isFailure) { serviceLost(generation); return }
            Thread({
                val result = runCatching {
                    check(!destroyed && generation == serviceGeneration && shellAuthorized())
                    if (recovery) {
                        check(reconnect.recoverBeforeReady(generation, { android.os.SystemClock.elapsedRealtime() },
                            { !destroyed && generation == serviceGeneration && shellAuthorized() },
                            { remote.runtimeUid() },
                            { SourceAppOpsPhoneJournal.recoverPending(this@PhoneProbeActivity,remote,expectedRecord) })) { "SOURCE_APPOPS_RECOVERY_PENDING" }
                        "SOURCE_APPOPS_RESTORED_NO_MEDIA_LAUNCH"
                    } else {
                        val uid = remote.runtimeUid()
                        check(uid == 2000) { "UserService UID=$uid" }
                        check(!destroyed && generation == serviceGeneration && shellAuthorized())
                        check(SourceAppOpsPhoneJournal.recoverPending(this@PhoneProbeActivity,remote)) { "SOURCE_APPOPS_RECOVERY_PENDING" }
                        remote.probeRuntime(owner)
                    }
                }
                runOnUiThread {
                    if (destroyed || generation != serviceGeneration || !binder.isBinderAlive ||
                        !shellAuthorized() || session != null) return@runOnUiThread
                    if (recovery && !reconnect.complete(generation, android.os.SystemClock.elapsedRealtime(), shellAuthorized(), result.isSuccess)) {
                        status.text = "SOURCE_APPOPS_RECOVERY_PENDING"; updateButtons(); return@runOnUiThread
                    }
                    result.onSuccess {
                        shell = remote
                        Log.i("TvLinkProbe", "userService runtime ready $it")
                        status.text = if(recovery) "源 AppOps 已恢复；未重启投屏，请重新配对。" else if(product) "已连接电视，请选择手机应用。" else "Shell 独立 Display 预检完成。请选择非私密测试应用。"
                    }.onFailure {
                        Log.w("TvLinkProbe", "userService runtime failed ${it.javaClass.simpleName}: ${it.message}")
                        status.text = "Shell 独立 Display 预检失败：${it.message}"
                    }
                    updateButtons()
                }
            }, "tvlink-shell-probe").start()
        }
        override fun onServiceDisconnected(name: ComponentName) { serviceLost(generation) }
        override fun onBindingDied(name: ComponentName) { serviceLost(generation) }
        override fun onNullBinding(name: ComponentName) { serviceLost(generation) }
    }

    private fun detachService(unbind: Boolean = true): ServiceConnection? {
        val old = service
        serviceDeath?.let { death -> serviceBinder?.let { runCatching { it.unlinkToDeath(death, 0) } } }
        serviceBinder = null; serviceDeath = null
        service = null; bound = false
        if (unbind) old?.let { runCatching { Shizuku.unbindUserService(args, it, false) } }
        return old
    }

    private fun serviceLost(generation: Long) {
        if (destroyed || generation != serviceGeneration) return
        val next = ++serviceGeneration
        shell = null; selectionEligible = false; touch = null
        if (reconnect.pending) reconnect.cancel()
        val pendingRecord = SourceAppOpsPhoneJournal.validPendingRecord(this)
        val recover = reconnect.begin(next, android.os.SystemClock.elapsedRealtime(), shellAuthorized(), pendingRecord != null)
        val old = detachService(unbind = !recover)
        if (recover) {
            val closing = session
            closing?.let { uiState.disconnect(it) }
            session = null
            closing?.let { Thread({ it.close() }, "tvlink-recovery-close").start() }
        } else session?.close()
        status.text = if(pendingRecord != null) "SOURCE_APPOPS_RECOVERY_PENDING_SHELL_DISCONNECTED" else "Shizuku 已断开"
        updateButtons()
        if (!recover) return
        recoveryHandler.postDelayed({
            if (!destroyed && next == serviceGeneration && reconnect.pending) {
                reconnect.cancel(); ++serviceGeneration
                val expired = detachService(unbind = false)
                expired?.let { Thread({ runCatching { Shizuku.unbindUserService(args, it, false) } }, "tvlink-recovery-detach").start() }
                status.text = "SOURCE_APPOPS_RECOVERY_PENDING_TIMEOUT"; updateButtons()
            }
        }, 8000)
        bindRecovery(next, old, checkNotNull(pendingRecord))
    }

    private fun bindRecovery(generation: Long, old: ServiceConnection?, expectedRecord: String) {
        if (!reconnect.accepts(generation, android.os.SystemClock.elapsedRealtime(), shellAuthorized())) return
        val current = connection(generation, true, expectedRecord)
        service = current; bound = true
        Thread({
            old?.let { runCatching { Shizuku.unbindUserService(args, it, false) } }
            if (destroyed || generation != serviceGeneration ||
                !reconnect.accepts(generation, android.os.SystemClock.elapsedRealtime(), shellAuthorized())) return@Thread
            runCatching {
                Shizuku.bindUserService(args, current)
                if (destroyed || generation != serviceGeneration || !shellAuthorized()) {
                    Shizuku.unbindUserService(args, current, false)
                }
            }.onFailure {
                runOnUiThread {
                    if (destroyed || generation != serviceGeneration) return@runOnUiThread
                    reconnect.cancel(); ++serviceGeneration; detachService(unbind = false)
                    status.text = "SOURCE_APPOPS_RECOVERY_PENDING_BIND_FAILED"
                }
                runCatching { Shizuku.unbindUserService(args, current, false) }
            }
        }, "tvlink-source-recovery-bind").start()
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
        if (destroyed || bound || reconnect.wasAttempted() || !Shizuku.pingBinder()) return
        if (!shellAuthorized()) { status.text = "需要用户主动授权 Shizuku，非 Shell 模式不支持"; return }
        bound = true
        val current = connection(++serviceGeneration, false)
        service = current
        runCatching { Shizuku.bindUserService(args, current) }.onFailure {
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
        val enumerated = packageManager.queryIntentActivities(filter, 0)
        val candidates = if (nativeSource) emptyList() else AppCatalogPolicy.rows(enumerated.map {
            AppCatalogPolicy.Candidate(it.activityInfo.sessionTaskEntry(), it.loadLabel(packageManager).toString(),
                packageManager.explainSessionLaunch(it.activityInfo))
        })
        val apps = if (nativeSource) enumerated.filter { it.activityInfo.packageName == DebugSourcePolicy.PACKAGE &&
            it.activityInfo.name == DebugSourcePolicy.ACTIVITY } else candidates.map { row ->
                enumerated.first { it.activityInfo.packageName == row.entry.packageName && it.activityInfo.name == row.entry.name }
            }
        if (nativeSource && apps.size != 1) { status.text = "未找到唯一项目测源入口，请由 Main 核验候选安装。"; return }
        if (apps.isEmpty()) { AlertDialog.Builder(this).setMessage(AppCatalogPolicy.EMPTY_TEXT).setPositiveButton("知道了", null).show(); return }
        val list = ListView(this).apply {
            contentDescription = "手机真实应用目录"
            adapter = object : BaseAdapter() {
                override fun getCount() = apps.size
                override fun getItem(position: Int) = apps[position]
                override fun getItemId(position: Int) = position.toLong()
                override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View =
                    LinearLayout(this@PhoneProbeActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(24, 16, 24, 16)
                        val app = apps[position]
                        val label = app.loadLabel(packageManager).toString()
                        tag = ComponentName(app.activityInfo.packageName, app.activityInfo.name).flattenToString()
                        contentDescription = app.activityInfo.packageName + ": " + label +
                            if (nativeSource) "" else ": " + candidates[position].explanation.text
                        addView(ImageView(this@PhoneProbeActivity).apply {
                            setImageDrawable(app.loadIcon(packageManager)); scaleType = ImageView.ScaleType.FIT_CENTER
                        }, LinearLayout.LayoutParams(64, 64))
                        addView(LinearLayout(this@PhoneProbeActivity).apply {
                            orientation = LinearLayout.VERTICAL
                            addView(TextView(this@PhoneProbeActivity).apply { text = label; textSize = 17f })
                            addView(TextView(this@PhoneProbeActivity).apply {
                                text = if (nativeSource) "项目签名测源，需专用资格检查" else candidates[position].explanation.text
                                textSize = 13f
                            })
                        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                        // 真正可点击的行仍统一进入 ListView 的安全选择回调。
                        setOnClickListener { row -> (parent as? ListView)?.performItemClick(row, position, getItemId(position)) }
                    }
            }
        }
        val dialog = AlertDialog.Builder(this).setTitle(if(nativeSource) "原生1080p60链路测试源（不计第三方验收）" else if(product) "选择手机应用" else "仅选择公开测试场景；不要选择私人、账号或受保护内容")
            .setView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                if (!nativeSource) addView(TextView(this@PhoneProbeActivity).apply { text = AppCatalogPolicy.VISIBILITY_NOTE })
                addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.55).toInt()))
            }).setNegativeButton("取消", null).create()
        list.setOnItemClickListener { _, _, index, _ ->
                if (!nativeSource) {
                    if (candidates[index].explanation.launch == null) {
                        AlertDialog.Builder(this).setMessage(candidates[index].explanation.text)
                            .setPositiveButton("知道了", null).show()
                        return@setOnItemClickListener
                    }
                    // Re-read current metadata; a cached catalog never grants launch authority.
                    val current = runCatching { packageManager.getActivityInfo(ComponentName(candidates[index].entry.packageName,
                        candidates[index].entry.name), 0) }.getOrNull()
                    val explanation = current?.let { packageManager.explainSessionLaunch(it) }
                    if (explanation?.launch == null) {
                        AlertDialog.Builder(this).setMessage(explanation?.text ?: "入口已不可见、停用或被移除，请重新打开目录。")
                            .setPositiveButton("知道了", null).show()
                        return@setOnItemClickListener
                    }
                }
                val app = apps[index]
                val name = if (nativeSource) "原生1080p60链路测试源" else app.loadLabel(packageManager).toString().take(80)
                val icon = app.loadIcon(packageManager)
                val bitmap = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888)
                icon.setBounds(0, 0, 80, 80)
                icon.draw(Canvas(bitmap))
                val bytes = ByteArrayOutputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out); out.toByteArray() }
                bitmap.recycle()
                val selected = AppCard(ComponentName(app.activityInfo.packageName, app.activityInfo.name).flattenToString(), name, bytes, nativeSource)
                val remote = shell ?: return@setOnItemClickListener
                if (session != null) return@setOnItemClickListener
                dialog.dismiss()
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
            }
        dialog.show()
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
                    if((product || endClosing) && !reconnect.pending) finish()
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
        reconnect.cancel(); ++serviceGeneration
        recoveryHandler.removeCallbacksAndMessages(null)
        pendingHeartbeat.shutdownNow()
        session?.close(); paired?.link?.close();paired=null
        Shizuku.removeBinderReceivedListener(received)
        debug?.end("activity_destroyed")
        Shizuku.removeBinderDeadListener(dead)
        Shizuku.removeRequestPermissionResultListener(permission)
        if (bound) service?.let { current ->
            if (reconnect.wasAttempted()) Thread({ runCatching { Shizuku.unbindUserService(args, current, true) } }, "tvlink-recovery-destroy").start()
            else runCatching { Shizuku.unbindUserService(args, current, true) }
        }
        super.onDestroy()
    }
}
