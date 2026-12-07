package dev.tvlink.receiver

import android.app.Activity
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.tvlink.diagnostics.SessionDebug
import dev.tvlink.protocol.Control
import dev.tvlink.protocol.ProbeEvidence.Phase
import dev.tvlink.protocol.ProbeInputLatch
import dev.tvlink.protocol.SecureLink
import dev.tvlink.protocol.TargetInput

class TvProbeActivity : Activity(), SurfaceHolder.Callback {
    private var paired: dev.tvlink.pair.PairedConnection.Connection? = null
    private var product=false
    private lateinit var root: FrameLayout
    private lateinit var video: SurfaceView
    private lateinit var cover: LinearLayout
    private lateinit var status: TextView
    private lateinit var pair: Button
    private lateinit var codeView: TextView
    private lateinit var app: Button
    private lateinit var icon: ImageView
    private var debug: SessionDebug? = null
    private var debugTokenRejected = false
    private var returning = 0L
    private var recoveringSurface: Pair<Long, Long>? = null
    private var backGeneration: Long? = null
    private var directionGeneration: Long? = null
    private var targetSurface: Surface? = null
    @Volatile private var surfaceGeometry = SurfaceGeometry()
    private var session: TvProbeSession? = null
    private var launchAllowed = false
    private var destroyed = false
    private var backDownAt = 0L
    private var consumedBack = false
    private var shortBackReady = false
    private val back = ProbeInputLatch()
    private val direction = ProbeInputLatch()
    private var directionKey = 0
    private val longBack = Runnable {
        val current = session ?: return@Runnable
        val request = current.requestId()
        if (request != 0L && back.matches(current, request)) {
            consumedBack = true
            current.returnToWall(request)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        paired=dev.tvlink.pair.PairedConnection.take();product=paired != null
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_FULLSCREEN)
        @Suppress("DEPRECATION") // M401A uses the legacy Window API.
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        runCatching { SessionDebug.claim(applicationContext, intent, BuildConfig.DEBUG) }
            .onSuccess { debug = it }.onFailure { debugTokenRejected = true }
        root = object : FrameLayout(this) {
            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                super.onSizeChanged(w, h, oldw, oldh)
                if (w == 0 || h == 0) return
                val width = minOf(w, h * 16 / 9)
                getChildAt(0)?.layoutParams = LayoutParams(width, width * 9 / 16, Gravity.CENTER)
            }
        }
        root.setBackgroundColor(Color.BLACK)
        addVideoSurface()
        cover = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            if(product) background=resources.getDrawable(R.drawable.v9_sky,theme) else setBackgroundColor(0xff10243a.toInt())
        }
        status = TextView(this).apply {
            text = if (debugTokenRejected) "Debug 运行标识无效或已使用" else "tvLink 独立投屏"
            textSize = 23f; setTextColor(-1)
        }
        codeView = TextView(this).apply { textSize = 22f; setTextColor(-1); visibility = View.GONE }
        pair = Button(this).apply { text = "开始一次性配对"; isEnabled = false; setOnClickListener { pair() } }
        app = Button(this).apply {
            visibility = View.GONE
            isEnabled = false
            isFocusable = true
            isFocusableInTouchMode = true
            setOnClickListener { session?.launch() }
        }
        icon = ImageView(this).apply { visibility = View.GONE; contentDescription = "来自手机的应用图标" }
        if(product) {
            val brand=ImageView(this).apply {setImageResource(R.drawable.v9_mark);contentDescription="tvLink"}
            cover.addView(brand,LinearLayout.LayoutParams(100,100))
            cover.addView(TextView(this).apply {text=android.os.Build.MODEL;setTextColor(-1);textSize=20f})
            cover.addView(android.widget.TextClock(this).apply {format24Hour="HH:mm";setTextColor(-1);textSize=20f})
            pair.visibility=View.GONE
        }
        cover.addView(status); cover.addView(codeView); cover.addView(pair)
        cover.addView(icon, LinearLayout.LayoutParams(100, 100)); cover.addView(app)
        root.addView(cover, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
    }

    private fun pair() {
        val surface = targetSurface?.takeIf { it.isValid } ?: return
        if (session != null || debugTokenRejected) return
        val evidence = debug
        if (evidence != null) debugTokenRejected = true
        val code = if(product) ByteArray(16) else SecureLink.newCode()
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        codeView.text = SecureLink.formatCode(code).chunked(8).joinToString(" ")
        codeView.visibility = if(product) View.GONE else View.VISIBLE
        if(product) codeView.text=""
        status.text = if(product) "已连接，等待手机选择应用" else "请在手机选择公开测试应用并输入此码。不要拍摄配对码。"
        pair.isEnabled = false
        lateinit var starting: TvProbeSession
        starting = TvProbeSession(surface, applicationContext, { surfaceGeometry }, { text -> runOnUiThread {
            if (session === starting) {
                status.text = text
                app.isEnabled = false
                app.isClickable = false
            }
        } }, { name, bytes, launchAllowed -> runOnUiThread {
            if (session !== starting) return@runOnUiThread
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth != 80 || bounds.outHeight != 80 || bounds.outMimeType != "image/png") {
                starting.close(); return@runOnUiThread
            }
            icon.setImageBitmap(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
            icon.visibility = View.VISIBLE
            app.text = if (launchAllowed) "启动：$name" else name
            app.visibility = View.VISIBLE
            this.launchAllowed = launchAllowed
            updateWall(starting)
            status.text = if (launchAllowed) "已认证。选择应用开始独立投屏。" else "已认证。第三方启动已暂停，手机任务的安全退出尚未验证。"
        } }, { id, showVideo -> runOnUiThread {
            if (session === starting && (if (showVideo) starting.inputRequest() == id else starting.requestId() == 0L || starting.isRecovering(id))) {
                video.visibility = View.VISIBLE
                cover.visibility = if (showVideo) View.INVISIBLE else View.VISIBLE
                if (showVideo && video.holder.surface.isValid && !codeView.isShown && codeView.text.isEmpty()) {
                    starting.surfaceVisible(id, video.width, video.height, root.width, root.height)
                }
                if (!showVideo) {
                    clearKeys()
                    app.isEnabled = false
                    app.isClickable = false
                    status.text = if (starting.isRecovering(id)) "连接中断，正在恢复当前应用…" else "正在结束旧目标…"
                }
            }
        } }, { id, reason -> runOnUiThread {
            if (session === starting && starting.requestId() == 0L) {
                recoveringSurface = null
                returning = id
                starting.wallMetric(Phase.WALL_CALLBACK, id)
                status.text = reason ?: "已认证。选择应用开始独立投屏。"
                replaceVideoSurface()
            }
        } }, { runOnUiThread {
            if (session === starting) hideCode()
        } }, { reason -> runOnUiThread {
            if (session === starting) {
                session = null
                recoveringSurface = null
                returning = 0
                clearKeys()
                launchAllowed = false
                hideCode()
                cover.visibility = View.VISIBLE
                app.visibility = View.GONE; icon.visibility = View.GONE; icon.setImageDrawable(null)
                app.isEnabled = false
                app.isClickable = false
                pair.isEnabled = false
                status.text = reason ?: "已断开。可重新配对。"
                if (!destroyed && targetSurface != null) replaceVideoSurface()
            }
                if(product && !destroyed) finish()
        } }, debug = evidence, recoverSurface = { request, generation -> runOnUiThread {
            if (session === starting && starting.isRecovering(request, generation)) {
                cover.visibility = View.VISIBLE
                clearKeys()
                recoveringSurface = request to generation
                replaceVideoSurface()
            }
        } }, paired = paired)
        session = starting
        paired=null
        starting.listen(code)
    }

    private fun updateWall(owner: TvProbeSession) {
        val onWall = FocusPolicy.currentWall(!destroyed && session === owner, owner.wallLive(), owner.requestId())
        if (!onWall || !app.isShown) return
        app.isEnabled = FocusPolicy.cardEnabled(onWall, launchAllowed, targetSurface?.isValid == true)
        app.isClickable = app.isEnabled
        if (FocusPolicy.requestFocus(onWall, app.isEnabled, app.isShown, app.isFocusable,
                app.isInTouchMode, app.isFocusableInTouchMode, app.isFocused)) app.requestFocus()
    }

    private fun hideCode() {
        codeView.text = ""
        codeView.visibility = View.GONE
        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    private fun addVideoSurface() {
        video = SurfaceView(this).apply { holder.addCallback(this@TvProbeActivity) }
        val width = minOf(root.width, root.height * 16 / 9)
        root.addView(video, 0, FrameLayout.LayoutParams(if (width > 0) width else -1,
            if (width > 0) width * 9 / 16 else -1, Gravity.CENTER))
    }

    private fun replaceVideoSurface() {
        targetSurface = null
        video.holder.removeCallback(this)
        root.removeView(video)
        addVideoSurface()
    }

    private fun clearKeys() {
        status.removeCallbacks(longBack)
        back.clear()
        direction.clear()
        directionKey = 0
        backDownAt = 0L
        shortBackReady = false
        backGeneration = null; directionGeneration = null
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val current = session
        val request = current?.requestId() ?: 0L
        if (event.keyCode == KeyEvent.KEYCODE_BACK && current != null) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                backDownAt = event.eventTime
                consumedBack = false
                shortBackReady = current.inputRequest() == request
                backGeneration = current.inputGeneration()
                back.down(current, request)
                status.postDelayed(longBack, 650)
            } else if (event.action == KeyEvent.ACTION_UP) {
                status.removeCallbacks(longBack)
                if (back.matches(current, request) && !event.isCanceled && !consumedBack) {
                    if (request == 0L || event.eventTime - backDownAt >= 650) current.returnToWall(request)
                    else if (shortBackReady) current.input(request, TargetInput(Control.BACK), backGeneration)
                }
                back.clear()
                backDownAt = 0L
                shortBackReady = false
            }
            return true
        }
        val action = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> Control.LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> Control.RIGHT
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> Control.SELECT
            else -> null
        }
        if (action != null && (request != 0L || directionKey == event.keyCode)) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && current != null && current.inputRequest() == request) {
                directionGeneration = current.inputGeneration()
                direction.down(current, request)
                directionKey = event.keyCode
            } else if (event.action == KeyEvent.ACTION_UP && directionKey == event.keyCode) {
                if (!event.isCanceled && direction.matches(current, request)) current?.input(request, TargetInput(action), directionGeneration)
                direction.clear()
                directionKey = 0
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (holder !== video.holder) return
        targetSurface = holder.surface
        surfaceGeometry = SurfaceGeometry(surfaceGeometry.generation + 1)
        val current = session
        if (current == null) {
            pair.isEnabled = !debugTokenRejected
            if(product && paired != null) pair() else pair.requestFocus()
        } else {
            val recovering = recoveringSurface
            if (recovering != null && current.isRecovering(recovering.first, recovering.second)) {
                current.surfaceReady(recovering.first, recovering.second, holder.surface)
                recoveringSurface = null
                return
            }
            recoveringSurface = null
            current.surface = holder.surface
            current.wallMetric(Phase.WALL_SURFACE, returning)
            updateWall(current)
            if (app.isEnabled) current.wallMetric(Phase.WALL_ENABLED, returning)
            returning = 0
        }
    }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (holder === video.holder) surfaceGeometry = SurfaceGeometry(surfaceGeometry.generation, width, height)
    }
    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (holder !== video.holder) return
        targetSurface = null; session?.close(); pair.isEnabled = false
    }

    override fun onDestroy() {
        destroyed = true
        clearKeys()
        session?.close();paired?.link?.close();paired=null
        debug?.end("activity_destroyed")
        super.onDestroy()
    }
}
