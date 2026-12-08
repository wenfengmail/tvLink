package dev.tvlink.diagnostics

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Process
import android.os.SystemClock
import android.util.Log
import dev.tvlink.protocol.SecureLink
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.Socket
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Opt-in evidence only: never a credential, launcher, or input channel. */
internal class SessionDebug private constructor(private val context: Context, private val token: String, private val claim: File, private val videoTcp: Boolean, private val audioNumeric: Boolean, private val audioTcp: Boolean, val audioUdp: Boolean, private val audioReceive: Boolean, val captureGpu: Boolean, val audioAac: Boolean) {
    var localSuppressionProbe: Boolean = false
        private set
    var sourceAppOpsProbe: Boolean = false
        private set
    var sourceAudioSession: Boolean = false
        private set
    private val receiveAdmission=dev.tvlink.protocol.AudioTcpAdmission(true,audioReceive && audioUdp)
    private val audioTcpAdmission=dev.tvlink.protocol.AudioTcpAdmission(true,audioTcp)
    val observeAudioTcp: Boolean get() = audioTcp
    private val audioClaimed=java.util.concurrent.atomic.AtomicBoolean()
    private var session: String? = null
    private var directory: File? = null
    private var terminal = false

    @Suppress("DEPRECATION") // LinkProperties inventory on API 28 and 36, without binding/rerouting.
    @Synchronized fun authenticated(link: SecureLink, socket: Socket, shellUid: Int? = null) {
        check(!terminal && session == null)
        val base = File(File(context.filesDir, "session-core"), "sessions").directory()
        val dir = File(base, link.sessionId)
        check(dir.mkdir()) { "Debug session already exists" }
        val local = socket.localAddress
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val matches = manager?.allNetworks?.mapNotNull { network ->
            val properties = manager.getLinkProperties(network) ?: return@mapNotNull null
            if (properties.linkAddresses.none { it.address == local }) return@mapNotNull null
            properties.interfaceName to manager.getNetworkCapabilities(network)
        }.orEmpty()
        val route = matches.singleOrNull()
        val caps = route?.second
        val wifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val ethernet = caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
        val vpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        directory = dir
        session = link.sessionId
        check(save(dir, "auth", 0, JSONObject().put("uid", Process.myUid()).put("shell_uid", shellUid ?: JSONObject.NULL)
            .put("local_ip", local.hostAddress).put("local_port", socket.localPort)
            .put("peer_ip", socket.inetAddress.hostAddress).put("peer_port", socket.port)
            .put("interface", route?.first ?: JSONObject.NULL).put("wifi", wifi).put("ethernet", ethernet).put("vpn", vpn)
            .put("route_verified", !route?.first.isNullOrEmpty() && caps != null && (wifi xor ethernet) && !vpn)))
        check(save(claim, "bound", 0, JSONObject()))
    }

    @Synchronized fun record(name: String, request: Long, detail: JSONObject = JSONObject()): Boolean {
        val dir = directory ?: return false
        // Terminal invalidates capture/control immediately. Cleanup receipts may arrive later.
        if (terminal && name !in setOf("cleanup", "release")) return false
        return save(dir, name, request, detail)
    }

    @Synchronized fun end(reason: String) {
        if (terminal) return
        terminal = true
        audioTcpAdmission.close()
        receiveAdmission.close()
        save(directory ?: claim, "terminal", 0, JSONObject().put("reason", reason))
    }

    @Synchronized fun mediaDirectory(request: Long): File? = directory?.takeUnless { terminal }?.let {
        File(it, "media-$request").takeIf(File::mkdir)
    }

    @Synchronized fun observeAac(request: Long, generation: Long): AacNumericJournal? {
        if(!audioAac || audioUdp || terminal || !audioClaimed.compareAndSet(false,true)) return null
        val parent=directory ?: return null
        return runCatching {
            val dir=File(parent,"aac-$request-g$generation");check(dir.mkdir())
            AacNumericJournal(dir,request,generation)
        }.getOrElse { Log.w("TvLinkAudio","aacJournalOpenError=${it.javaClass.simpleName}");null }
    }

    fun observeAudio(request: Long, generation: Long, stride: Long = 5): AudioNumericJournal? {
        if(!audioNumeric || terminal || !audioClaimed.compareAndSet(false,true))return null
        val parent=directory ?: return null
        return runCatching {
            val dir=File(parent,"audio-$request-g$generation");check(dir.mkdir())
            AudioNumericJournal(dir,request,generation,stride)
        }.getOrElse { Log.w("TvLinkAudio","numericOpenError=${it.javaClass.simpleName}");null }
    }

    @Synchronized fun observeAuthenticatedAudio(peer: SecureLink, boundParentSession: String, request: Long, generation: Long,
        expectedRequest: Long, expectedGeneration: Long, current: Boolean): SessionVideoTcpObserver? {
        if(terminal || !audioTcpAdmission.admitBound(peer,boundParentSession,session,request,expectedRequest,
                generation,expectedGeneration,current))return null
        val dir=directory ?: return null
        var observer: SessionVideoTcpObserver? = null
        return runCatching {
            Log.i("TvLinkTcp","audioAuthenticated=true parentBindingMatches=true peerSessionDiffers=${peer.sessionId != boundParentSession}")
            val file=File(dir,"audio-tcp-$request-g$generation.jsonl")
            check(file.createNewFile())
            SessionVideoTcpObserver(peer.diagnosticSocket,file,request,generation,true).also { observer=it;it.start() }
        }.getOrElse { observer?.close();Log.w("TvLinkTcp","audioObserverUnavailable=${it.javaClass.simpleName}");null }
    }

    @Synchronized fun observeReceive(peer: SecureLink, parent: String, request: Long, generation: Long,
        expectedRequest: Long, expectedGeneration: Long, current: Boolean, udp: Boolean): AudioReceiveJournal? {
        if(terminal || !udp || generation!=1L || !receiveAdmission.admitBound(peer,parent,session,request,
            expectedRequest,generation,expectedGeneration,current)) return null
        val dir=directory ?: return null
        return runCatching {
            val file=File(dir,"audio-receive-$request-g$generation.csv")
            check(file.createNewFile())
            AudioReceiveJournal(file)
        }.getOrElse { Log.w("TvLinkAudio","receiveObserverUnavailable=true");null }
    }

    fun observeVideo(socket: Socket, request: Long, generation: Long): SessionVideoTcpObserver? {
        if(!videoTcp || terminal)return null
        val dir=directory ?: return null
        val file=File(dir,"video-tcp-$request-g$generation.jsonl")
        return runCatching {
            check(file.createNewFile())
            SessionVideoTcpObserver(socket,file,request,generation).also { it.start() }
        }.getOrElse { Log.w("TvLinkTcp","observerUnavailable=${it.javaClass.simpleName}");null }
    }

    private fun save(dir: File, name: String, id: Long, detail: JSONObject): Boolean = runCatching {
        val out = File(dir, if (id == 0L) "$name.json" else "$name-$id.json")
        val part = File(dir, out.name + ".part")
        check(!out.exists() && part.createNewFile())
        detail.put("token", token).put("session", session ?: JSONObject.NULL).put("request", id)
            .put("elapsed_ms", SystemClock.elapsedRealtime())
        part.writeText(detail.toString() + "\n", Charsets.US_ASCII)
        Files.move(part.toPath(), out.toPath(), StandardCopyOption.ATOMIC_MOVE)
        true
    }.getOrElse {
        Log.w("TvLinkProbe", "session-core evidence unavailable: $name (${it.javaClass.simpleName})")
        false
    }

    companion object {
        const val CAPTURE_GPU_EXTRA = "dev.tvlink.debug.CAPTURE_GPU"
        const val EXTRA = "dev.tvlink.debug.SESSION_RUN"
        const val AUDIO_RECEIVE_EXTRA = "dev.tvlink.debug.AUDIO_RECEIVE"
        const val AUDIO_AAC_EXTRA = "dev.tvlink.debug.AUDIO_AAC"
        const val LOCAL_SUPPRESSION_PROBE_EXTRA = "dev.tvlink.debug.LOCAL_SUPPRESSION_PROBE"
        const val SOURCE_APPOPS_PROBE_EXTRA = "dev.tvlink.debug.SOURCE_APPOPS_PROBE"
        const val SOURCE_AUDIO_SESSION_EXTRA = "dev.tvlink.debug.SOURCE_AUDIO_SESSION"
        const val AUDIO_UDP_EXTRA = "dev.tvlink.debug.AUDIO_UDP"
        const val AUDIO_TCP_EXTRA = "dev.tvlink.debug.AUDIO_TCP"
        const val AUDIO_NUMERIC_EXTRA = "dev.tvlink.debug.AUDIO_NUMERIC"
        const val VIDEO_TCP_EXTRA = "dev.tvlink.debug.VIDEO_TCP"
        private val tokenPattern = Regex("[0-9a-f]{32}")
        private fun File.directory(): File = apply {
            if (!isDirectory && !mkdirs() && !isDirectory) throw IOException("Debug evidence directory unavailable")
        }

        fun claim(context: Context, intent: Intent, debugBuild: Boolean): SessionDebug? {
            if (!debugBuild || (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0) return null
            if (!intent.hasExtra(EXTRA)) return null
            val token = intent.getStringExtra(EXTRA)?.takeIf(tokenPattern::matches)
                ?: throw IllegalArgumentException("Invalid session run token")
            val base = File(context.filesDir, "session-core/claims").directory()
            val claim = File(base, token)
            check(claim.mkdir()) { "Debug run token already used" }
            return SessionDebug(context, token, claim,intent.getBooleanExtra(VIDEO_TCP_EXTRA,false),intent.getBooleanExtra(AUDIO_NUMERIC_EXTRA,false),intent.getBooleanExtra(AUDIO_TCP_EXTRA,false),intent.getBooleanExtra(AUDIO_UDP_EXTRA,false),intent.getBooleanExtra(AUDIO_RECEIVE_EXTRA,false),intent.getBooleanExtra(CAPTURE_GPU_EXTRA,false),intent.getBooleanExtra(AUDIO_AAC_EXTRA,false)).also {
                it.localSuppressionProbe = intent.getBooleanExtra(LOCAL_SUPPRESSION_PROBE_EXTRA, false)
                it.sourceAppOpsProbe = intent.getBooleanExtra(SOURCE_APPOPS_PROBE_EXTRA, false)
                it.sourceAudioSession = intent.getBooleanExtra(SOURCE_AUDIO_SESSION_EXTRA, false)
                check(!(it.sourceAppOpsProbe && it.sourceAudioSession)) { "Conflicting source audio flags" }
            }
        }
    }
}
