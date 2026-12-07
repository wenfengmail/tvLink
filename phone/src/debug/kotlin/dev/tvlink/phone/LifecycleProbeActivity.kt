package dev.tvlink.phone

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.widget.TextView
import dev.tvlink.protocol.Control
import dev.tvlink.protocol.ProbeMedia
import dev.tvlink.protocol.SecureLink
import rikka.shizuku.Shizuku
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** ADB entry guarded by DUMP; no arguments select any app, host, command, or arbitrary input. */
class LifecycleProbeActivity : Activity() {
    private enum class Mode { RELEASE, OWNER_DEATH, DISCONNECT, CANDIDATES }
    private lateinit var text: TextView
    private var selected: Mode? = null
    private var service: IShellDiagnostics? = null
    private var bound = false
    private var running = false
    private val args by lazy { Shizuku.UserServiceArgs(ComponentName(this, ShellDiagnostics::class.java))
        .version(5).tag("probe002-lifecycle").processNameSuffix("lifecycle").daemon(false) }
    private val received = Shizuku.OnBinderReceivedListener { bind() }
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service = IShellDiagnostics.Stub.asInterface(binder)
            startIfReady()
        }
        override fun onServiceDisconnected(name: ComponentName) { service = null }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        text = TextView(this).apply { text = "DIAGNOSTIC_ONLY · lifecycle"; textSize = 24f }
        setContentView(text)
        accept(intent)
        Shizuku.addBinderReceivedListenerSticky(received)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        accept(intent)
        bind()
        startIfReady()
    }

    private fun accept(intent: Intent) {
        check(display?.displayId == 0)
        if (selected != null) return
        selected = Mode.entries.firstOrNull { it.name == intent.getStringExtra("mode") }
        if (selected == null) text.text = "DIAGNOSTIC_ONLY · fixed mode required"
    }

    private fun bind() {
        if (isDestroyed || bound || !Shizuku.pingBinder()) return
        if (Shizuku.getUid() != 2000 || Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            Log.e(LIFECYCLE_TAG, "DIAGNOSTIC_ONLY blocked existingShizukuShellGrantRequired=true")
            return
        }
        bound = true
        Shizuku.bindUserService(args, connection)
    }

    private fun startIfReady() {
        val shell = service ?: return
        val mode = selected ?: return
        if (running) return
        running = true
        text.text = "DIAGNOSTIC_ONLY · $mode"
        val controlTask = taskId
        Thread({
            val result = runCatching {
                check(shell.runtimeUid() == 2000)
                Log.i(LIFECYCLE_TAG, "DIAGNOSTIC_ONLY begin mode=$mode controlTask=$controlTask shellUid=2000")
                when (mode) {
                    Mode.DISCONNECT -> disconnect(shell)
                    Mode.CANDIDATES -> candidates(shell)
                    Mode.RELEASE, Mode.OWNER_DEATH -> direct(shell, mode)
                }
            }
            result.onSuccess { Log.i(LIFECYCLE_TAG, "DIAGNOSTIC_ONLY appDone mode=$mode") }
                .onFailure { Log.e(LIFECYCLE_TAG, "DIAGNOSTIC_ONLY failed mode=$mode", it) }
            runOnUiThread {
                if (mode == Mode.OWNER_DEATH && bound) {
                    runCatching { Shizuku.unbindUserService(args, connection, false) }
                    bound = false
                    service = null
                }
                text.text = "DIAGNOSTIC_ONLY · $mode · ${if (result.isSuccess) "app done" else "failed"}"
                selected = null
                running = false
            }
        }, "tvlink-lifecycle-probe").start()
    }

    private fun direct(shell: IShellDiagnostics, mode: Mode) {
        val token = Binder()
        var dead = false
        ImageReader.newInstance(1920, 1080, PixelFormat.RGBA_8888, 2).use { reader ->
            val id = shell.launchLifecycleFixture(token)
            try {
                Log.i(LIFECYCLE_TAG, "DIAGNOSTIC_ONLY attached mode=$mode ${shell.attach(token, reader.surface)}")
                waitForColor(reader, 22, 122, 58)
                check(!shell.input(Binder(), Control.DOWN.ordinal, 0.5f, 0.5f))
                check(shell.input(token, Control.DOWN.ordinal, 0.5f, 0.5f))
                waitForColor(reader, 140, 64, 36)
                Log.i(LIFECYCLE_TAG, "DIAGNOSTIC_ONLY live mode=$mode display=$id markerSurfaceColors=base,pressed wrongTokenRejected=true")
                SystemClock.sleep(3_500)
                if (mode == Mode.OWNER_DEATH) {
                    val death = CountDownLatch(1)
                    val binder = shell.asBinder()
                    binder.linkToDeath({ death.countDown() }, 0)
                    shell.killLifecycleDisplayOwner(token)
                    check(death.await(4, TimeUnit.SECONDS)) { "No display owner Binder death" }
                    dead = true
                    check(runCatching { shell.input(token, Control.DOWN.ordinal, 0.5f, 0.5f) }.isFailure)
                    Log.i(LIFECYCLE_TAG, "DIAGNOSTIC_ONLY ownerBinderDied display=$id staleTransportRejected=true")
                } else {
                    shell.quiesce(token)
                    check(!shell.input(token, Control.UP.ordinal, 0.5f, 0.5f))
                    reader.close()
                    shell.stop(token)
                    check(!shell.input(token, Control.DOWN.ordinal, 0.5f, 0.5f))
                    Log.i(LIFECYCLE_TAG, "DIAGNOSTIC_ONLY release display=$id inputRejectedBeforeAfter=true")
                }
            } finally {
                if (!dead) shell.stop(token)
            }
        }
    }

    private fun waitForColor(reader: ImageReader, r: Int, g: Int, b: Int) {
        val deadline = SystemClock.elapsedRealtime() + 4_000
        do {
            reader.acquireLatestImage()?.use { image ->
                val plane = image.planes.single()
                val offset = plane.rowStride * 300 + plane.pixelStride * 300
                val bytes = plane.buffer
                fun matches(i: Int, value: Int) = kotlin.math.abs((bytes.get(offset + i).toInt() and 255) - value) <= 4
                if (matches(0, r) && matches(1, g) && matches(2, b)) {
                    Log.i(LIFECYCLE_TAG, "DIAGNOSTIC_ONLY surfaceSample ns=${image.timestamp} rgb=$r,$g,$b")
                    return
                }
            }
            SystemClock.sleep(35)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("No expected fixture pixel in diagnostic Surface")
    }

    private fun disconnect(shell: IShellDiagnostics) {
        val loopback = InetAddress.getByName("127.0.0.1")
        val code = SecureLink.newCode()
        val closed = CountDownLatch(1)
        ServerSocket(0, 1, loopback).use { listener ->
            listener.soTimeout = 6_000
            val phone = PhoneProbeSession(shell, "", byteArrayOf(), {}, { closed.countDown() }, listener.localPort)
            try {
                phone.connect(loopback.hostAddress!!, code.copyOf())
                listener.accept().use { socket ->
                    SecureLink.authenticate(socket, code, phone = false).use { peer ->
                        check(peer.read().type == SecureLink.Type.WALL)
                        peer.write(SecureLink.Type.LAUNCH, 1L)
                        val until = SystemClock.elapsedRealtime() + 9_000
                        var samples = 0
                        while (SystemClock.elapsedRealtime() < until) {
                            val record = peer.read()
                            if (record.type == SecureLink.Type.FRAME && record.request == 1L) {
                                if (++samples == 1) Log.i(LIFECYCLE_TAG, "DIAGNOSTIC_ONLY live mode=DISCONNECT session=${peer.sessionTag}")
                                if (samples >= 20) break
                            } else check(record.type != SecureLink.Type.ERROR) { "Phone rejected diagnostic loopback launch" }
                        }
                        check(samples >= 20) { "No bounded diagnostic media sample" }
                        Log.i(LIFECYCLE_TAG, "DIAGNOSTIC_ONLY peerClose session=${peer.sessionTag} request=1 encodedRecords=$samples")
                    }
                }
                check(closed.await(5, TimeUnit.SECONDS)) { "Peer EOF did not close phone session" }
            } finally {
                phone.close()
                code.fill(0)
            }
        }
    }

    private fun candidates(shell: IShellDiagnostics) {
        val publicPackages = setOf("org.videolan.vlc", "tv.danmaku.bili", "com.zhihu.android", "com.coolapk.market",
            "com.phoenix.read", "com.autonavi.minimap", "com.baidu.BaiduMap")
        val filter = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        for (result in packageManager.queryIntentActivities(filter, 0).filter { it.activityInfo.packageName in publicPackages }) {
            val activity = result.activityInfo
            val component = ComponentName(activity.packageName, activity.name).flattenToString()
            val label = result.loadLabel(packageManager).toString().replace('\n', ' ').take(70)
            Log.i(LIFECYCLE_TAG, "DIAGNOSTIC_ONLY candidate name=$label component=$component launchMode=${activity.launchMode} " +
                "documentMode=${activity.documentLaunchMode} alias=${activity.targetActivity != null} eligible=${shell.launchEligible(component)}")
        }
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(received)
        if (bound) runCatching { Shizuku.unbindUserService(args, connection, false) }
        super.onDestroy()
    }
}
