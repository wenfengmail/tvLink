package dev.tvlink.diagnostics

import android.app.Activity
import android.app.KeyguardManager
import android.os.Bundle
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import dev.tvlink.protocol.SecureLink
import dev.tvlink.protocol.WiredBytes
import dev.tvlink.protocol.WiredBytes.Direction

/** Debug launcher only. Normal user-visible one-time-code pairing, without entering the media UI. */
class WiredBytesActivity : Activity() {
    private val phone get() = packageName == "dev.tvlink.phone"
    private val quota by lazy { WiredBytes.Quota(filesDir) }
    private lateinit var status: TextView
    private lateinit var pass: EditText
    private lateinit var codeView: TextView
    private lateinit var pair: Button
    private lateinit var run: Button
    private lateinit var forward: Button
    private lateinit var reverse: Button
    private var selected: Direction? = null
    private var session: WiredBytesRun? = null
    private var resumed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(24, 24, 24, 24)
        }
        status = TextView(this).apply { text = "等待配对 · 明确选择一个方向"; textSize = 20f }
        forward = Button(this).apply { text = "选择正向：手机发送"; setOnClickListener { select(Direction.FORWARD) } }
        reverse = Button(this).apply { text = "选择反向：电视发送"; setOnClickListener { select(Direction.REVERSE) } }
        pass = EditText(this).apply {
            hint = "电视屏幕上的一次性 32 位配对码"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            transformationMethod = PasswordTransformationMethod.getInstance()
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            visibility = View.GONE
        }
        codeView = TextView(this).apply { textSize = 22f; visibility = View.GONE; isSaveEnabled = false }
        pair = Button(this).apply {
            text = if (phone) "验证配对码并连接电视" else "开始一次性配对"
            setOnClickListener { pair() }
        }
        run = Button(this).apply {
            text = "Debug 有线公共字节诊断（15s）"
            visibility = View.GONE
            setOnClickListener {
                if (!resumed || locked()) return@setOnClickListener
                isEnabled = false
                session?.arm()
            }
        }
        listOf(status, forward, reverse, pass, codeView, pair, run).forEach(panel::addView)
        setContentView(panel)
        refresh()
    }

    private fun locked() = getSystemService(KeyguardManager::class.java)?.let { it.isDeviceLocked || it.isKeyguardLocked } != false

    private fun select(direction: Direction) {
        if (!resumed || locked() || session != null || !quota.available(direction)) return
        selected = direction
        status.text = if (direction.phoneSends) "已选择正向 · 手机发送 · 纯公共字节" else "已选择反向 · 电视发送 · 纯公共字节"
        pass.text.clear()
        refresh()
    }

    private fun refresh() {
        forward.isEnabled = session == null && quota.available(Direction.FORWARD)
        reverse.isEnabled = session == null && quota.available(Direction.REVERSE)
        pair.isEnabled = session == null && selected != null
        pass.visibility = if (phone && pair.isEnabled) View.VISIBLE else View.GONE
    }

    private fun pair() {
        val direction = selected ?: return
        if (!resumed || locked() || session != null || !quota.available(direction)) return
        val code = if (phone) {
            val secret = runCatching { SecureLink.parseCode(pass.text.toString()) }.getOrElse {
                status.text = "需要电视显示的 32 位一次性配对码"
                return
            }
            pass.text.clear()
            secret
        } else {
            val secret = SecureLink.newCode()
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            codeView.text = SecureLink.formatCode(secret).chunked(8).joinToString(" ")
            codeView.visibility = View.VISIBLE
            secret
        }
        status.text = if (phone) "正在认证电视" else "请在手机输入一次性配对码。不要拍摄配对码。"
        lateinit var opened: WiredBytesRun
        opened = WiredBytesRun(applicationContext, phone, direction) { text -> runOnUiThread {
            if (session !== opened || isDestroyed) return@runOnUiThread
            status.text = text
            hideCode()
            val canRun = !phone && resumed && text.startsWith("已认证")
            run.visibility = if (canRun) View.VISIBLE else View.GONE
            run.isEnabled = canRun
            if (text.startsWith("等待配对")) {
                session = null
                selected = null
                refresh()
            }
        } }
        session = opened
        refresh()
        opened.open(code)
    }

    private fun hideCode() {
        codeView.text = ""
        codeView.visibility = View.GONE
        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
    }

    override fun onStop() {
        resumed = false
        hideCode()
        pass.text.clear()
        session?.close()
        super.onStop()
    }
}
