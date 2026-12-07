package dev.tvlink.receiver

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.tvlink.pair.AndroidTrustStore
import dev.tvlink.pair.Discovery
import dev.tvlink.pair.NsdDiscovery
import dev.tvlink.pair.PairEnrollment
import dev.tvlink.pair.PairRejectedException
import dev.tvlink.pair.PairSocket
import dev.tvlink.pair.TrustedPeer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.ServerSocket
import java.net.SocketTimeoutException

/** TV-side pair flow.
 *  Advertises via NSD on _tvlink._tcp and listens on enroll port.
 *  Runs tvEnroll handshake per incoming connection.
 *  First-time pairing requires explicit TV Allow button; reconnect with already-trusted phones skips confirm. */
class PairViewModel(application: Application) : AndroidViewModel(application) {

    sealed class UiState {
        object Idle : UiState()
        data class Advertising(val serviceName: String) : UiState()
        data class IncomingRequest(val fromPhoneName: String, val sas: String) : UiState()
        data class Success(val sessionId: String, val peerName: String, val sas: String, val mode: String) : UiState()
        data class Error(val message: String) : UiState()
    }

    private val app: Context = application.applicationContext
    private val trust by lazy { AndroidTrustStore(app) }
    private val discovery: Discovery by lazy { NsdDiscovery(app) { stage,code ->
        val epoch=generation
        onMain {
            if(epoch==generation && state !is UiState.Success && state !is UiState.IncomingRequest) {
                if(stage=="ADVERTISE") state=UiState.Error("广播失败：$code，请重新等待连接")
                if(stage=="ADVERTISE_READY") state=UiState.Advertising(tvName)
            }
        }
    } }
    @Volatile private var generation=0L
    private var serverSocket: ServerSocket? = null
    @Volatile private var currentSocket: java.net.Socket? = null
    private var acceptJob: Job? = null
    @Volatile private var allowDeferred: CompletableDeferred<Boolean>? = null
    private val tvName by lazy { "tvLink-TV-${android.os.Build.MODEL}" }

    var state: UiState by mutableStateOf<UiState>(UiState.Idle)
        private set

    private fun onMain(block: () -> Unit) =
        viewModelScope.launch(Dispatchers.Main.immediate) { block() }

    fun startAdvertising() {
        if(currentSocket?.isClosed == false && state is UiState.Success) return
        stop()
        try {
            val identity=trust.getOrCreateIdentity()
            serverSocket=ServerSocket().apply { reuseAddress=true;bind(java.net.InetSocketAddress(Discovery.ENROLL_PORT),1) }
            discovery.advertise(identity.fingerprint,tvName,Discovery.ENROLL_PORT)
            state=UiState.Advertising(tvName)
            acceptLoop()
        } catch(e: Exception) { stop(); state=UiState.Error(dev.tvlink.pair.pairStorageError(e)) }
    }

    private fun acceptLoop() {
        acceptJob = viewModelScope.launch(Dispatchers.IO) {
            val ss = serverSocket ?: return@launch
            while (isActive) {
                val socket = runCatching { ss.accept() }.getOrNull() ?: break
                if(currentSocket?.isClosed == false) { socket.close(); continue }
                currentSocket=socket
                val epoch=generation
                launch { handleIncoming(socket,epoch) }
            }
        }
    }

    private suspend fun handleIncoming(socket: java.net.Socket, epoch: Long) {
        val io = PairSocket(socket)
        var transferred = false
        var phoneName = "手机"
        val approval=CompletableDeferred<Boolean>()
        try {
            val identity = trust.getOrCreateIdentity()
            val signer = trust.signer()

            val result = PairEnrollment.tvEnroll(
                io = io,
                signer = signer,
                identityPub = identity.publicDer,
                trustStore = trust,
                tvName = tvName,
                allowAutoAcceptForTrusted = true,
                onSas = { sas ->
                    // We don't know phone's name yet in this callback —
                    // tvEnroll parses the phone name inside itself. We'll show it via state update below.
                    kotlinx.coroutines.runBlocking { withContext(Dispatchers.Main) {
                        check(epoch == generation && currentSocket === socket) { "cancelled" }
                        allowDeferred=approval;state=UiState.IncomingRequest(phoneName,sas)
                    } }
                },
                onAllow = { _ ->
                    // tvEnroll's own trust check handles auto-skip for reconnect;
                    // this callback only fires for first-time pairing.
                    kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeoutOrNull(55_000) { approval.await() } } ?: false
                },
                mode = null,
                onPeer = { phoneName=it },
            )

            check(epoch == generation && currentSocket === socket && !socket.isClosed) { "cancelled" }
            // Save trust
            trust.saveTrusted(
                TrustedPeer(
                    identity = result.peerIdentityFingerprint,
                    publicKeyDer = result.peerIdentityPub,
                    role = TrustedPeer.Role.PHONE,
                    displayName = result.peerName,
                    firstPairedAtMs = System.currentTimeMillis(),
                    lastSeenAtMs = System.currentTimeMillis(),
                    lastAddress = socket.inetAddress.hostAddress,
                )
            )

            dev.tvlink.pair.PairedConnection.put(socket,result)
            io.handoff(); transferred=true
            withContext(Dispatchers.Main) {
                if(epoch == generation && currentSocket === socket) state = UiState.Success(
                    sessionId = result.sessionId,
                    peerName = result.peerName,
                    sas = result.sas,
                    mode = result.mode,
                )
            }
        } catch (e: PairRejectedException) {
            withContext(Dispatchers.Main) { if(epoch == generation && currentSocket === socket) state = UiState.Error("配对被拒绝，请重试") }
        } catch (e: SocketTimeoutException) {
            withContext(Dispatchers.Main) { if(epoch == generation && currentSocket === socket) state = UiState.Error("peer handshake timeout") }
        } catch (e: Exception) {
            withContext(Dispatchers.Main) { if(epoch == generation && currentSocket === socket) state = UiState.Error(dev.tvlink.pair.pairStorageError(e)) }
        } finally {
            if(!transferred) runCatching { io.close() }
            approval.complete(false)
            if(epoch == generation) allowDeferred=null
        }
    }

    fun allow() { allowDeferred?.complete(true) }
    fun reject() { allowDeferred?.complete(false) }

    fun stop() {
        generation++
        allowDeferred?.complete(false); allowDeferred=null
        if(state !is UiState.Success) runCatching { currentSocket?.close() }
        acceptJob?.cancel(); acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { discovery.stopAdvertise() }
    }

    fun reset() {
        stop()
        state = UiState.Idle
        startAdvertising()
    }

    override fun onCleared() {
        super.onCleared()
        stop()
        dev.tvlink.pair.PairedConnection.clear()
    }
}
