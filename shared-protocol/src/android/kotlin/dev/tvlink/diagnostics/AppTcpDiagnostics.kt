package dev.tvlink.diagnostics

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import dev.tvlink.protocol.HdmiCapture
import dev.tvlink.protocol.ProbeEvidence
import dev.tvlink.protocol.TcpInfo
import dev.tvlink.protocol.TcpSample
import dev.tvlink.protocol.TcpSampleWindow
import dev.tvlink.protocol.WiredSocketRoute
import org.json.JSONObject
import java.io.File
import java.net.Socket
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Debug-only observer of an already authenticated, project-owned TCP connection. */
class AppTcpDiagnostics private constructor(
    private val socket: Socket, private val context: Context, private val sender: Boolean,
    private val hdmi: HdmiCapture.Selection?, private val readWifi: (() -> String)?,
    private val visible: AppVisibleControl? = null,
) {
    private val root = context.filesDir
    private val socketObserver = SocketObserver(socket)
    val isHdmi get() = hdmi != null
    private val isPhoneWired get() = hdmi?.capture?.profile == HdmiCapture.Profile.PHONE_WIRED
    private val headless = if (isHdmi || visible != null) null else ProbeEvidence.selectHeadless(root)
    val isHeadless get() = headless != null
    val isBoundedMedia get() = visible != null || isHeadless || isHdmi
    val timingSlot get() = headless?.capture?.timingSlot
    private val wired = if (isBoundedMedia) null else ProbeEvidence.claimWiredCapture(root)
    val isWiredCapture get() = wired != null
    val allowsNextRound get() = wired == ProbeEvidence.WiredCapture.SUSTAINED ||
        hdmi?.capture?.profile == HdmiCapture.Profile.SUSTAINED
    private var qualified = false
    private var capture: Capture? = null
    private var retainedTimer: ScheduledThreadPoolExecutor? = null
    @Volatile private var boundedWindow: TcpSampleWindow? = null

    fun withinMediaLimit() = visible?.live() ?: (boundedWindow?.contains(System.nanoTime()) != false)

    @Synchronized fun timingDirectory(request: Long): File? =
        capture?.takeIf { it.request == request }?.let { visible?.mediaDirectory() ?: hdmi?.capture?.directoryFor(request) }

    private data class LinkCapture(val directory: File, val worker: ScheduledThreadPoolExecutor)

    private class Capture(val request: Long, val evidence: ProbeEvidence, val window: TcpSampleWindow, val limit: () -> Unit) {
        var link: LinkCapture? = null
        val sampler = executor("tvlink-tcp-info")
        val timer = executor("tvlink-tcp-limit")
        fun stopSampling() { window.stop(); sampler.shutdown() }
    }

    @Synchronized fun start(request: Long, limit: (Long) -> Unit): ProbeEvidence? {
        if (!qualified || capture != null || socket.isClosed || (isHdmi && !withinMediaLimit())) return null
        val hdmiCapture = hdmi?.capture
        val route = if (isPhoneWired) AppWiredRoute.read(context, sender, socket) else null
        if (route != null && (hdmiCapture == null || !saveLink(hdmiCapture.directory, "route-launch", route.json) ||
                route.proof.status != WiredSocketRoute.Status.VERIFIED)) return null
        val profile = headless?.capture
        val evidence = when {
            visible != null -> visible.start()?.let(ProbeEvidence::openVisibleMedia)
            isHdmi -> hdmiCapture?.reserve(request)?.let(ProbeEvidence::openHdmiMedia)
            isHeadless -> profile?.let { ProbeEvidence.reserveHeadlessMedia(root, it) }
            wired != null -> ProbeEvidence.reserveWiredMedia(root, wired)
            else -> ProbeEvidence.reserveTcpMedia(root)
        } ?: return null
        val startNs = System.nanoTime()
        val window = if (visible != null) {
            evidence.visibleTcpWindow(startNs, TimeUnit.MILLISECONDS.toNanos(visible.remainingMs()))
        } else {
            TcpSampleWindow(startNs, hdmiCapture?.profile?.spanNs ?: profile?.spanNs ?: wired?.spanNs ?: TcpSampleWindow.SPAN_NS)
        }
        val spanNs = window.spanNs
        val mine = Capture(request, evidence, window) { limit(TimeUnit.NANOSECONDS.toSeconds(spanNs)) }
            .also { capture = it }
        if (isBoundedMedia) boundedWindow = mine.window
        evidence.record(ProbeEvidence.Metric(ProbeEvidence.Phase.BEGIN, request, recordNs = mine.window.startNs))
        val directory = hdmiCapture?.directoryFor(request)
        if (directory != null && (hdmiCapture.profile == HdmiCapture.Profile.LINK || isPhoneWired)) {
            mine.link = LinkCapture(directory, executor("tvlink-link-evidence")).also {
                if (route != null) it.wiredSnapshot(request, ProbeEvidence.Phase.BEGIN, route)
                else it.snapshot(request, stop = false)
            }
        }
        // The visible scope already has an earlier, whole-session deadline.
        if (visible == null) mine.timer.schedule({ expire(mine) },
            (spanNs - (System.nanoTime() - mine.window.startNs)).coerceAtLeast(0), TimeUnit.NANOSECONDS)
        mine.sampler.scheduleWithFixedDelay({
            val ns = System.nanoTime()
            if (mine.window.admit(ns)) {
                val sample = snapshot(request, ns)
                synchronized(this) {
                    if (capture === mine && sample.endNs - mine.window.startNs < spanNs) {
                        evidence.recordTcp(sample)
                    }
                }
            }
        }, 0, TcpSampleWindow.PERIOD_NS, TimeUnit.NANOSECONDS)
        return evidence
    }

    private fun expire(mine: Capture) {
        synchronized(this) {
            if (capture === mine) finishCapture(mine.request, ProbeEvidence.Phase.TCP_LIMIT)
            else if (!isPhoneWired || retainedTimer !== mine.timer) return
            retainedTimer = null
            mine.timer.shutdown()
        }
        if (!isPhoneWired || !socket.isClosed) mine.limit()
    }

    @Synchronized fun stop(request: Long) {
        // Let the limit task close the session even when the media loop sees the boundary first.
        if (visible == null && isBoundedMedia && request != 0L && !withinMediaLimit()) return
        finishCapture(request, ProbeEvidence.Phase.STOP)
    }

    private fun finishCapture(request: Long, phase: ProbeEvidence.Phase) {
        val mine = capture?.takeIf { request == it.request || request == 0L } ?: return
        capture = null
        mine.stopSampling()
        if (isPhoneWired && phase == ProbeEvidence.Phase.STOP) retainedTimer = mine.timer
        else mine.timer.shutdown()
        mine.evidence.record(ProbeEvidence.Metric(phase, mine.request))
        mine.link?.let {
            if (isPhoneWired) it.wiredSnapshot(mine.request, phase)
            else it.snapshot(mine.request, stop = true)
        }
        if (isHdmi && phase == ProbeEvidence.Phase.STOP) {
            hdmi?.capture?.cancel(mine.request)
            // Return-to-wall stays paired briefly, but does not extend PROBE-013's session deadline.
            if (!isPhoneWired) boundedWindow = null
        }
    }

    fun afterSocketClose() {
        synchronized(this) {
            stop(0)
            retainedTimer?.shutdown()
            retainedTimer = null
        }
        socketObserver.afterSocketClose()
    }

    private fun snapshot(request: Long, start: Long) = socketObserver.snapshot(request, start)

    /** Observe only this descriptor, without selecting or claiming any media capture profile. */
    internal class SocketObserver(private val socket: Socket) {
        private var borrowed: ParcelFileDescriptor? = null // API 26–28 aliases the Socket's descriptor.

        fun afterSocketClose() = synchronized(socket) {
            // Never close a valid borrowed descriptor. The Socket/its outstanding I/O owns it.
            borrowed?.takeIf { !it.fileDescriptor.valid() }?.let { runCatching { it.close() } }
            borrowed = null
        }

        fun snapshot(request: Long, start: Long = System.nanoTime()): TcpSample {
            val raw = ByteArray(256)
            val queues = IntArray(TcpInfo.QueueField.entries.size) { -1 }
            val size = synchronized(socket) {
                if (socket.isClosed) -9 // EBADF, no syscall needed after Socket.close().
                else try {
                    if (!nativeReady) -38 // ENOSYS
                    else if (Build.VERSION.SDK_INT >= 29) {
                        ParcelFileDescriptor.fromSocket(socket)?.use { nativeSnapshot(it.fd, raw, queues) } ?: -9
                    } else {
                        // Hold the wrapper until Socket.close(); neither closing nor detaching it while
                        // live is safe. Socket.close() synchronizes on the same Socket on these APIs.
                        val fd = borrowed ?: ParcelFileDescriptor.fromSocket(socket)?.also { borrowed = it }
                        if (fd == null) -9 else nativeSnapshot(fd.fd, raw, queues)
                    }
                } catch (_: Exception) { -5 } // EIO; record inability to observe, never fail the link.
            }
            val fields = TcpInfo.parse(raw, size.coerceIn(0, raw.size), ByteOrder.nativeOrder())
            val values = TcpInfo.QueueField.entries.associateWith { queues[it.ordinal] }
            return TcpSample(request, start, System.nanoTime(), Build.VERSION.SDK_INT, TcpInfo.Reading(size, fields, values))
        }
    }

    private fun prove() {
        val profile = headless?.capture
        if ((isHeadless && profile == null) || (isHdmi && hdmi?.capture == null)) return
        val sample = snapshot(0, System.nanoTime())
        val dir = hdmi?.capture?.directory ?: File(root, profile?.directory ?: wired?.directory ?: "probe006")
        val proof = File(dir, "capability.jsonl")
        qualified = runCatching {
            (dir.isDirectory || dir.mkdir()) && proof.createNewFile() && run {
                proof.writeText(sample.capabilityJson(), Charsets.US_ASCII)
                sample.reading.usable(sender)
            }
        }.getOrDefault(false)
        if (isPhoneWired) {
            val route = AppWiredRoute.read(context, sender, socket)
            qualified = saveLink(dir, "route-preflight", route.json) &&
                route.proof.status == WiredSocketRoute.Status.VERIFIED && qualified
        } else if (qualified && hdmi?.capture?.profile == HdmiCapture.Profile.LINK) preflight(dir)
    }

    private fun LinkCapture.wiredSnapshot(request: Long, phase: ProbeEvidence.Phase, launchRoute: AppWiredRoute.Reading? = null) {
        val anchor = LinkTelemetry.clock()
        // Sample synchronously while the descriptor can still be owned by this socket; failure stays explicit.
        val tcp = snapshot(request, System.nanoTime())
        val terminal = phase != ProbeEvidence.Phase.BEGIN
        val endpoints = if (terminal) AppWiredRoute.endpoints(socket) else null
        worker.execute {
            try {
                val entry = JSONObject().put("request", request).put("event", anchor).put("phase", phase.name)
                    .put("tcp", JSONObject(tcp.edgeJson()))
                    .put("route", (launchRoute ?: AppWiredRoute.read(context, sender, endpoints)).json)
                if (!sender) entry.put("ethernet", LinkTelemetry.ethernet())
                saveLink(directory, if (terminal) "wired-stop" else "wired-begin", entry)
            } finally {
                if (terminal) worker.shutdown()
            }
        }
    }

    private fun LinkCapture.snapshot(request: Long, stop: Boolean) {
        val anchor = LinkTelemetry.clock()
        val delay = if (sender && stop) 3_300L else 0L // Let one framework poll include the terminal interval.
        worker.schedule({
            try {
                val entry = JSONObject().put("request", request).put("event", anchor)
                if (!sender) entry.put("ethernet", LinkTelemetry.ethernet())
                if (sender && stop) entry.put("wifi", wifiSnapshot())
                saveLink(directory, if (stop) "link-stop" else "link-begin", entry)
            } finally {
                if (stop) worker.shutdown()
            }
        }, delay, TimeUnit.MILLISECONDS)
    }

    private fun wifiSnapshot(): JSONObject = runCatching { JSONObject(checkNotNull(readWifi).invoke()) }
        .getOrElse { JSONObject().put("status", "service_unavailable") }

    private fun preflight(dir: File) {
        val worker = executor("tvlink-link-preflight")
        if (!sender) worker.execute {
            try { saveLink(dir, "ethernet-preflight", LinkTelemetry.ethernet()) } finally { worker.shutdown() }
        } else worker.execute {
            try {
                saveLink(dir, "wifi-preflight-1", wifiSnapshot())
                // Ensure an independent framework poll, not two copies of the same ring head.
                if (!socket.isClosed) worker.schedule({
                    try {
                        if (!socket.isClosed) saveLink(dir, "wifi-preflight-2", wifiSnapshot())
                    } finally { worker.shutdown() }
                }, 4, TimeUnit.SECONDS) else worker.shutdown()
            } catch (_: Exception) { worker.shutdown() }
        }
    }

    private fun saveLink(dir: File, name: String, entry: JSONObject) = runCatching {
        val temp = File(dir, "$name.json.part")
        if (!temp.createNewFile()) false else {
            temp.writeText(entry.toString() + "\n", Charsets.US_ASCII)
            Files.move(temp.toPath(), File(dir, "$name.json").toPath())
            true
        }
    }.getOrDefault(false)

    companion object {
        private val nativeReady by lazy {
            try { System.loadLibrary("tvlink_tcp_observer"); true } catch (_: LinkageError) { false }
        }

        @JvmStatic private external fun nativeSnapshot(fd: Int, raw: ByteArray, queues: IntArray): Int

        fun inspectVisible(socket: Socket, context: Context, sender: Boolean, scope: AppVisibleControl, tag: String): AppTcpDiagnostics? {
            // Do not invoke any historical selection/claim path, including on rejection.
            if (!scope.authenticated(socket, tag)) return null
            return AppTcpDiagnostics(socket, context, sender, null, null, scope).apply { qualified = true }
        }

        fun inspect(socket: Socket, context: Context, sender: Boolean, legacyPair: Boolean, readWifi: (() -> String)? = null): AppTcpDiagnostics? {
            val wiredPair = AppWiredRoute.endpoints(socket)?.let { WiredSocketRoute.matches(sender, it) } == true
            val hdmi = HdmiCapture.claim(context.filesDir, legacyPair, wiredPair)
            if (!legacyPair && hdmi == null) return null
            return AppTcpDiagnostics(socket, context, sender, hdmi, readWifi).apply { prove() }
        }

        private fun executor(name: String) = ScheduledThreadPoolExecutor(1) { job ->
            Thread(job, name).apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true; setExecuteExistingDelayedTasksAfterShutdownPolicy(false) }
    }
}
