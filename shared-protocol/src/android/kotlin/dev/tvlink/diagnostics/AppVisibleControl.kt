package dev.tvlink.diagnostics

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Process
import android.os.SystemClock
import dev.tvlink.protocol.PublicClock
import dev.tvlink.protocol.VisibleControl
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.Socket
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** The host can approve arm only after matching the two post-authentication route receipts. */
class AppVisibleControl private constructor(private val context: Context, private val role: VisibleControl.Role,
                                            private val slot: VisibleControl.Slot) {
    private val timer = ScheduledThreadPoolExecutor(1) { job -> Thread(job, "tvlink-visible-limit").apply { isDaemon = true } }
        .apply { setExecuteExistingDelayedTasksAfterShutdownPolicy(false); removeOnCancelPolicy = true }
    private val directory = slot.directory
    @Volatile private var proof: VisibleControl.Route? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var tag: String? = null
    @Volatile private var media: File? = null
    private val clock = slot.qualified?.let { PublicClock.Challenge() }
    private var routeElapsed = 0L
    private var currentRequest = 0L

    fun watch(armed: () -> Unit = {}, stop: () -> Unit) {
        timer.schedule(stop, slot.remainingMs(), TimeUnit.MILLISECONDS)
        timer.scheduleWithFixedDelay({
            if (!slot.live()) stop()
            else if (poll()) armed()
        }, 0, 200, TimeUnit.MILLISECONDS)
    }

    @Synchronized private fun poll(): Boolean {
        if (!slot.live()) return false
        if (clock != null) publishClock(clock)
        val expected = proof ?: return false
        return slot.pendingArm() && (clock == null || clock.fresh(SystemClock.elapsedRealtime())) &&
            socket?.let { readRoute(it, expected.tag) } == expected && slot.arm(expected.armToken(slot.selection))
    }

    private fun publishClock(clock: PublicClock.Challenge) {
        val binding = slot.qualified ?: return
        val proof = proof ?: return
        val query = directory.resolve("clock.query")
        val nonce = runCatching {
            if (!Files.isRegularFile(query.toPath(), NOFOLLOW_LINKS) || query.length() != 33L) return
            query.readText(Charsets.US_ASCII).removeSuffix("\n")
        }.getOrNull() ?: return
        if (!clock.begin(nonce, SystemClock.elapsedRealtime()) || !query.delete()) return
        val routeCurrent = socket?.let { readRoute(it, proof.tag) } == proof
        val now = SystemClock.elapsedRealtime()
        val wall = System.currentTimeMillis()
        val ready = currentRequest > 0 && (role != VisibleControl.Role.TV || !directory.resolve("surface-off").exists())
        val state = slot.state(now, wall, currentRequest, ready)
        val status = JSONObject().put("schema", 1).put("scope", binding.scope).put("candidate", binding.candidate)
            .put("nonce", nonce).put("selection", slot.selection).put("role", role.label)
            .put("session", proof.tag).put("uid", proof.uid).put("route_elapsed_ms", routeElapsed)
            .put("elapsed_ms", now).put("wall_ms", wall).put("elapsed_end_ms", binding.elapsedEnd)
            .put("wall_end_ms", binding.wallEnd).put("request", state.request).put("ready", state.ready)
            .put("live", state.live).put("armed", state.armed).put("media", state.media).put("ended", state.ended)
            .put("status", if (state.live && routeCurrent) "ok" else "unavailable")
        if (writeClock(status) && state.live && routeCurrent && !state.armed) clock.published(now)
    }

    private fun writeClock(status: JSONObject): Boolean = runCatching {
        val bytes = (status.toString() + "\n").toByteArray(Charsets.US_ASCII)
        val part = directory.resolve("clock.status.part")
        if (bytes.size > 1024 || !part.createNewFile()) return@runCatching false
        try {
            FileOutputStream(part).use { it.write(bytes) }
            Files.move(part.toPath(), directory.resolve("clock.status").toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            true
        } finally {
            part.delete()
        }
    }.getOrDefault(false)

    val postfix: Boolean get() = slot.postfix || clock != null

    fun inputAccepted(request: Long, kind: dev.tvlink.protocol.Control) {
        val session = tag ?: return
        if (postfix && request == 1L) android.util.Log.i("TvLinkProbe", "postfix_input session=$session request=$request kind=$kind accepted=true")
    }

    enum class WallFocus { NONE, GAIN, LOSS }

    data class OwnWall(val shown: Boolean, val enabled: Boolean, val clickable: Boolean,
                       val focusable: Boolean, val focusableInTouchMode: Boolean, val focused: Boolean,
                       val inTouchMode: Boolean, val requestFocusResult: Boolean?, val focus: WallFocus) {
        fun json(): JSONObject = JSONObject().put("shown", shown).put("enabled", enabled)
            .put("clickable", clickable).put("focusable", focusable).put("focusable_in_touch_mode", focusableInTouchMode)
            .put("focused", focused).put("in_touch_mode", inTouchMode)
            .put("request_focus_result", requestFocusResult ?: JSONObject.NULL).put("focus_event", focus.name)
    }

    val focusScope: Boolean get() = role == VisibleControl.Role.TV && PublicClock.hasWallFocus(slot.qualified?.scope)

    fun wallFocusChanged(focus: WallFocus) {
        val session = proof?.tag ?: return
        if (focusScope) android.util.Log.i("TvLinkProbe", "own_wall_focus session=$session event=${focus.name}")
    }

    @Synchronized fun armedWall(authWall: OwnWall?, armedWall: OwnWall) {
        val binding = slot.qualified ?: return
        val route = proof ?: return
        if (!focusScope || currentRequest != 0L || !slot.ready()) return
        write("wall.json", JSONObject().put("schema", 1).put("scope", binding.scope)
            .put("selection", slot.selection).put("candidate", binding.candidate).put("session", route.tag)
            .put("uid", route.uid).put("target_application", VisibleControl.TARGET)
            .put("elapsed_ms", SystemClock.elapsedRealtime()).put("request", currentRequest).put("armed", true)
            .put("auth_wall", authWall?.json() ?: JSONObject.NULL).put("armed_wall", armedWall.json()))
    }

    fun live() = slot.live()
    fun armed() = slot.ready()
    fun mediaDirectory() = media
    fun remainingMs() = slot.remainingMs()

    @Synchronized fun authenticated(connection: Socket, sessionTag: String): Boolean {
        if (!live() || socket != null) return false
        tag = sessionTag
        socket = connection
        val observed = readRoute(connection, sessionTag)
        val observedAt = SystemClock.elapsedRealtime()
        val receipt = JSONObject().put("schema", 1).put("selection", slot.selection).put("role", role.label)
            .put("session", sessionTag).put("uid", Process.myUid()).put("elapsed_ms", observedAt)
            .put("status", if (observed == null) "route_not_verified" else "verified")
        observed?.let {
            receipt.put("interface", it.network.iface).put("wifi", it.network.wifi).put("ethernet", it.network.ethernet)
                .put("vpn", it.network.vpn).put("local_ip", it.endpoints.localIp).put("local_port", it.endpoints.localPort)
                .put("peer_ip", it.endpoints.peerIp).put("peer_port", it.endpoints.peerPort)
        }
        if (!write("route.json", receipt) || observed == null) return false
        routeElapsed = observedAt
        proof = observed
        return true
    }

    @Synchronized fun start(): File? {
        val expected = proof ?: return null
        if (socket?.let { readRoute(it, expected.tag) } != expected) return null
        return slot.start()?.also { media = it }
    }

    @Synchronized fun target(display: Int, request: Long, shellReceipt: String): Boolean {
        val task = Regex("\\btask=([1-9][0-9]*)\\b").find(shellReceipt)?.groupValues?.get(1)?.toIntOrNull() ?: return false
        val written = live() && display > 0 && request > 0 && write("target.json", JSONObject().put("display", display)
            .put("task", task).put("request", request).put("session", tag))
        if (written) currentRequest = request
        return written
    }

    @Synchronized fun surfaceReady(request: Long) {
        if (live() && request > 0 && write("surface.json", JSONObject().put("request", request)
                .put("session", tag).put("own_surface_valid", true))) currentRequest = request
    }

    @Synchronized fun invalidateSurface() {
        currentRequest = 0
        directory.resolve("surface-off").mkdir()
    }

    @Synchronized fun cleanup(request: Long, ok: Boolean) {
        currentRequest = 0
        write("cleanup.json", JSONObject().put("request", request).put("released", ok).put("session", tag))
    }

    @Synchronized fun end(reason: String) {
        slot.end()
        clock?.end()
        if (clock != null) directory.resolve("clock.status").delete()
        timer.shutdown()
        write("terminal.json", JSONObject().put("reason", reason).put("session", tag ?: JSONObject.NULL)
            .put("elapsed_ms", SystemClock.elapsedRealtime()))
    }

    @Suppress("DEPRECATION")
    private fun readRoute(socket: Socket, sessionTag: String): VisibleControl.Route? {
        val endpoints = AppWiredRoute.endpoints(socket) ?: return null
        val links = runCatching {
            val manager = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching null
            manager.allNetworks.mapNotNull { network ->
                val props = manager.getLinkProperties(network) ?: return@mapNotNull null
                if (props.linkAddresses.none { it.address.hostAddress == endpoints.localIp }) return@mapNotNull null
                val caps = manager.getNetworkCapabilities(network)
                VisibleControl.Network(props.interfaceName.takeIf { caps != null },
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true,
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true,
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true)
            }
        }.getOrNull()
        return VisibleControl.prove(role, endpoints, links, sessionTag, Process.myUid(), slot.qualified)
            ?.takeUnless { slot.qualified != null && it.tag in setOf(PublicClock.OLD_SESSION, VisibleControl.OLD_SESSION) }
    }

    private fun write(name: String, json: JSONObject) = runCatching {
        val file = directory.resolve(name)
        val part = directory.resolve("$name.part")
        if (file.exists() || !part.createNewFile()) return@runCatching false
        FileOutputStream(part).use { it.write((json.toString() + "\n").toByteArray(Charsets.US_ASCII)); it.fd.sync() }
        Files.move(part.toPath(), file.toPath())
        true
    }.getOrDefault(false)

    companion object {
        fun entry(intent: Intent): VisibleControl.Entry? = runCatching {
            VisibleControl.entry(intent.extras?.keySet().orEmpty(), intent::getStringExtra)
        }.getOrElse { VisibleControl.Entry("", true) }

        fun enter(context: Context, role: VisibleControl.Role, entry: VisibleControl.Entry,
                  expectedPeer: String? = null): AppVisibleControl? {
            if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0 ||
                !role.identity(Build.MODEL, Build.DEVICE, Build.MANUFACTURER, Build.VERSION.SDK_INT)) return null
            val slot = when {
                entry.qualified -> VisibleControl.Slot.enterQualified(context.filesDir, role, entry, SystemClock::elapsedRealtime,
                    System::currentTimeMillis, expectedPeer)
                entry.postfix -> VisibleControl.Slot.enterPostfix(context.filesDir, role, entry, SystemClock::elapsedRealtime,
                    System::currentTimeMillis)
                else -> VisibleControl.Slot.enter(context.filesDir, role, entry.selection, SystemClock::elapsedRealtime,
                    System::currentTimeMillis)
            } ?: return null
            return AppVisibleControl(context, role, slot)
        }
    }
}
