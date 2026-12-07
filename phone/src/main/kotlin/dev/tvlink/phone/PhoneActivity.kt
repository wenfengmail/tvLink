package dev.tvlink.phone

import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.media.MediaCodec
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.view.Display
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import dev.tvlink.diagnostics.*
import dev.tvlink.protocol.CodecProgress
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class PhoneActivity : ComponentActivity() {
    private lateinit var log: DiagnosticLog
    private val worker = Executors.newSingleThreadExecutor()
    private var state by mutableStateOf(PermissionSnapshot.OFFLINE)
    private var serviceUid by mutableStateOf<Int?>(null)
    private var busy by mutableStateOf(false)
    private var cancelDisplay: AtomicBoolean? = null
    private var bound = false
    private var destroyed = false

    private val args by lazy {
        Shizuku.UserServiceArgs(ComponentName(this, ShellDiagnostics::class.java))
            .daemon(false).processNameSuffix("diagnostics").tag("env002").version(1)
    }
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (destroyed || !bound || binder == null || state != PermissionSnapshot.AUTHORIZED_SHELL) return
            val service = IShellDiagnostics.Stub.asInterface(binder)
            runCatching { service.runtimeUid() }.onSuccess {
                serviceUid = it
                log.append("shizuku userServiceUid=$it appUid=${Process.myUid()}")
                if (it != 2000) unbindProbe()
            }.onFailure { log.append("shizuku userServiceUid failed=${it.javaClass.simpleName}") }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceUid = null
            cancelDisplay?.set(true)
            log.append("shizuku userService disconnected")
        }
    }
    private val received = Shizuku.OnBinderReceivedListener { refreshPermission() }
    private val dead = Shizuku.OnBinderDeadListener {
        if (!destroyed) {
            unbindProbe()
            state = PermissionSnapshot.OFFLINE
            log.append("shizuku binder disconnected")
        }
    }
    private val permissionResult = Shizuku.OnRequestPermissionResultListener { request, result ->
        if (!destroyed && request == REQUEST_SHIZUKU) {
            log.append("shizuku permissionResult=$result")
            refreshPermission()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        log = ViewModelProvider(this)[DiagnosticLog::class.java]
        Shizuku.addRequestPermissionResultListener(permissionResult)
        Shizuku.addBinderDeadListener(dead)
        Shizuku.addBinderReceivedListenerSticky(received)
        setContent {
            MaterialTheme {
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val stateText = when (state) {
                        PermissionSnapshot.OFFLINE -> R.string.shizuku_offline
                        PermissionSnapshot.UNSUPPORTED_VERSION -> R.string.shizuku_unsupported_version
                        PermissionSnapshot.NOT_AUTHORIZED -> R.string.shizuku_not_authorized
                        PermissionSnapshot.AUTHORIZED_SHELL -> R.string.shizuku_authorized_shell
                        PermissionSnapshot.UNSUPPORTED_UID -> R.string.shizuku_unsupported_uid
                    }
                    Text(getString(R.string.app_name), style = MaterialTheme.typography.titleLarge)
                    Text(getString(R.string.shizuku_intro))
                    Text(getString(R.string.shizuku_state, getString(stateText)))
                    Text(getString(R.string.shizuku_user_service_uid,
                        serviceUid?.toString() ?: getString(R.string.shizuku_uid_unknown)))
                    Button(enabled = state == PermissionSnapshot.NOT_AUTHORIZED, onClick = ::requestPermission) {
                        Text(getString(R.string.shizuku_request))
                    }
                    Button(onClick = ::refreshPermission) { Text(getString(R.string.shizuku_refresh)) }
                    Text(getString(R.string.owned_display_scope))
                    Button(enabled = serviceUid == 2000 && !busy, onClick = ::runOwnedDisplay) {
                        Text(getString(R.string.owned_display_run))
                    }
                    log.lines.forEach { Text(it) }
                }
            }
        }
        log.append("phone api=${Build.VERSION.SDK_INT} appUid=${Process.myUid()}")
        log.append("third-party launchable count=${visibleThirdPartyCount()} scope=launcher_visibility")
        log.append("third-party display, target injection, audio and panel power: not tested")
        busy = true
        worker.execute {
            try {
                runCatching { probePhoneCodecs() }
                    .onFailure { emit("phone inventory failed=${it.javaClass.simpleName}: ${it.message}") }
            } finally {
                runOnUiThread { if (!destroyed) busy = false }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::log.isInitialized) refreshPermission()
    }

    private fun refreshPermission() {
        if (destroyed) return
        val online = Shizuku.pingBinder()
        val version = if (online) runCatching { Shizuku.getVersion() }.getOrNull() else null
        val granted = version != null && version >= 11 && runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        val uid = if (granted) runCatching { Shizuku.getUid() }.getOrNull() else null
        state = PermissionSnapshot.from(online, version, granted, uid)
        log.append("shizuku binder=$online version=$version granted=$granted serverUid=$uid state=$state")
        if (state != PermissionSnapshot.AUTHORIZED_SHELL) {
            unbindProbe()
        } else if (!bound) {
            val permissions = listOf("ADD_TRUSTED_DISPLAY", "CAPTURE_VIDEO_OUTPUT", "INJECT_EVENTS", "CAPTURE_AUDIO_OUTPUT", "DEVICE_POWER")
            permissions.forEach { name ->
                val rc = runCatching { Shizuku.checkRemotePermission("android.permission.$name") }.getOrNull()
                log.append("shizuku remotePermission=$name grantCode=$rc capability=not_tested")
            }
            bound = true
            runCatching { Shizuku.bindUserService(args, connection) }.onFailure {
                bound = false
                log.append("shizuku bindUserService failed=${it.javaClass.simpleName}: ${it.message}")
            }
        }
    }

    private fun requestPermission() {
        refreshPermission()
        if (state != PermissionSnapshot.NOT_AUTHORIZED) return
        runCatching {
            if (Shizuku.shouldShowRequestPermissionRationale()) {
                log.append("shizuku previously denied; review tvLink in Shizuku > Authorized applications")
            } else {
                Shizuku.requestPermission(REQUEST_SHIZUKU)
            }
        }.onFailure { log.append("shizuku request failed=${it.javaClass.simpleName}: ${it.message}") }
    }

    private fun unbindProbe() {
        serviceUid = null
        cancelDisplay?.set(true)
        if (!bound) return
        bound = false
        runCatching { Shizuku.unbindUserService(args, connection, true) }
            .onFailure { log.append("shizuku unbind failed=${it.javaClass.simpleName}") }
    }

    private fun visibleThirdPartyCount(): Int {
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return packageManager.queryIntentActivities(launcher, 0).map { it.activityInfo.applicationInfo }
            .filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 && !it.packageName.startsWith("dev.tvlink.") }
            .distinctBy { it.packageName }.size
    }

    private fun emit(line: String) = runOnUiThread { if (!destroyed) log.append(line) }

    private fun probePhoneCodecs() {
        val candidates = listCodecs(encoder = true, emit = ::emit)
        listCodecs(encoder = false, emit = ::emit)
        for (mime in listOf(AVC, HEVC)) {
            for (candidate in candidates.filter { it.mime == mime && it.surfaceColor == true }) {
                if (Thread.currentThread().isInterrupted) return
                var stage = CodecProgress(candidate.widthHeightRate)
                var codec: MediaCodec? = null
                var surface: android.view.Surface? = null
                try {
                    val encoder = MediaCodec.createByCodecName(candidate.name).also { codec = it }
                    encoder.configure(encoderFormat(mime), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    stage = stage.configured()
                    surface = encoder.createInputSurface()
                    encoder.start()
                    stage = stage.started()
                    emit("phone encoder name=${candidate.name} mime=$mime stage=${stage.stage} frames=not_tested")
                    break
                } catch (e: Exception) {
                    emit("phone encoder name=${candidate.name} stage=${stage.stage} failed=${e.javaClass.simpleName}: ${e.message}")
                } finally {
                    runCatching { codec?.release() }
                    surface?.release()
                }
            }
        }
    }

    private fun runOwnedDisplay() {
        refreshPermission()
        if (serviceUid != 2000 || busy) return
        busy = true
        val cancelled = AtomicBoolean(false).also { cancelDisplay = it }
        worker.execute {
            var codec: MediaCodec? = null
            var surface: android.view.Surface? = null
            var virtual: android.hardware.display.VirtualDisplay? = null
            try {
                val candidate = listCodecs(true) {}.first { it.mime == AVC && it.surfaceColor == true }
                val encoder = MediaCodec.createByCodecName(candidate.name).also { codec = it }
                encoder.configure(encoderFormat(AVC), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val input = encoder.createInputSurface().also { surface = it }
                encoder.start()
                if (cancelled.get()) return@execute
                val manager = getSystemService(DisplayManager::class.java)
                val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
                val display = checkNotNull(manager.createVirtualDisplay("tvLink ENV-002 owned", WIDTH, HEIGHT, 240, input, flags))
                virtual = display
                val id = display.display.displayId
                check(id > Display.DEFAULT_DISPLAY)
                emit("owned display id=$id creator=ordinary_app appUid=${Process.myUid()} flags=OWN_CONTENT_ONLY|PRESENTATION codec=${candidate.name} size=1920x1080 privilegedTarget=not_tested")
                runOnUiThread {
                    if (destroyed || cancelled.get() || serviceUid != 2000) return@runOnUiThread
                    val intent = Intent(this, DisplayMarkerActivity::class.java).putExtra("display_id", id)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                    runCatching {
                        if (Build.VERSION.SDK_INT >= 29) {
                            val activities = getSystemService(ActivityManager::class.java)
                            check(activities.isActivityStartAllowedOnDisplay(this, id, intent))
                        }
                        startActivity(intent, ActivityOptions.makeBasic().setLaunchDisplayId(id).toBundle())
                    }.onFailure {
                        cancelled.set(true)
                        emit("owned launch failed=${it.javaClass.simpleName}: ${it.message}")
                    }
                }
                val end = SystemClock.elapsedRealtime() + 3500
                val info = MediaCodec.BufferInfo()
                var samples = 0
                while (!cancelled.get() && !Thread.currentThread().isInterrupted && SystemClock.elapsedRealtime() < end) {
                    val index = encoder.dequeueOutputBuffer(info, 20_000)
                    if (index >= 0) {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) samples++
                        encoder.releaseOutputBuffer(index, false)
                    }
                }
                emit("owned display id=$id encodedSamples=$samples cancelled=${cancelled.get()} markerPixels=not_verified")
            } catch (e: Exception) {
                emit("owned display failed=${e.javaClass.simpleName}: ${e.message}")
            } finally {
                cancelled.set(true)
                virtual?.release()
                runCatching { codec?.release() }
                surface?.release()
                runOnUiThread { if (!destroyed) busy = false }
            }
        }
    }

    override fun onDestroy() {
        destroyed = true
        unbindProbe()
        Shizuku.removeBinderReceivedListener(received)
        Shizuku.removeBinderDeadListener(dead)
        Shizuku.removeRequestPermissionResultListener(permissionResult)
        worker.shutdownNow()
        super.onDestroy()
    }

    private companion object { const val REQUEST_SHIZUKU = 42 }
}
