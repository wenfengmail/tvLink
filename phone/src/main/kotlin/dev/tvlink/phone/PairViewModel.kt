package dev.tvlink.phone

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
import java.net.Socket
import java.net.SocketTimeoutException

/** Phone-side pair flow.
 *  Uses NsdDiscovery to find TVs, opens TCP socket to TV's enroll port,
 *  and drives PairEnrollment.phoneEnroll for the handshake.
 *  Trusted peers skip interactive SAS confirm (still locally verified). */
class PairViewModel(application: Application) : AndroidViewModel(application) {

    data class DeviceRow(
        val device: Discovery.Device,
        val trusted: Boolean,
        val online: Boolean = true,
    )

    sealed class UiState {
        object Idle : UiState()
        object Discovering : UiState()
        data class ShowingDevices(
            val devices: List<DeviceRow>,
            val trustedIds: Set<String>,
        ) : UiState()
        data class Connecting(val deviceName: String) : UiState()
        data class ShowSas(val sas: String, val deviceName: String) : UiState()
        data class Success(val sessionId: String, val peerName: String, val sas: String) : UiState()
        data class Error(val message: String) : UiState()
    }

    private val app: Context = application.applicationContext
    private val trust by lazy { AndroidTrustStore(app) }
    var discoveryMessage: String? by mutableStateOf(null)
        private set
    private val discovery: Discovery by lazy { NsdDiscovery(app) { stage,code ->
        val epoch=generation
        onMain { if(epoch==generation) discoveryMessage="${if(stage=="RESOLVE") "等待响应（解析失败）" else "发现失败"}：$code" }
    } }
    private val discovered = HashMap<String, DeviceRow>()
    @Volatile private var generation = 0L
    @Volatile private var activeSocket: Socket? = null
    private var discoverJob: Job? = null
    private var connectJob: Job? = null
    @Volatile private var sasMatchDeferred: CompletableDeferred<Boolean>? = null

    var state: UiState by mutableStateOf<UiState>(UiState.Idle)
        private set

    private fun onMain(block: () -> Unit) =
        viewModelScope.launch(Dispatchers.Main.immediate) { block() }

    private fun refreshDeviceList() {
        if (state is UiState.Connecting || state is UiState.ShowSas || state is UiState.Success) return
        val peers = trust.listTrusted()
        val ids = peers.map { it.identity }.toSet()
        val rows = discovered.values.map { it.copy(trusted=it.device.identity in ids) }.toMutableList()
        peers.filter { it.identity !in discovered }.forEach { peer ->
            rows.add(DeviceRow(Discovery.Device(peer.identity,peer.displayName,"",Discovery.ENROLL_PORT,peer.publicKeyDer),true,false))
        }
        state = UiState.ShowingDevices(rows.sortedWith(compareByDescending<DeviceRow>{it.trusted}.thenBy{it.device.name}),ids)
    }
    fun startDiscovery() {
        if (connectJob?.isActive == true || state is UiState.Success) return
        stopDiscovery()
        discoveryMessage="正在发现，等待响应"
        state = UiState.Discovering
        val epoch = generation
        try {
            refreshDeviceList()
            discovery.discover(60_000, { device -> onMain {
                if(epoch == generation) { discoveryMessage="已发现设备，点击连接";discovered[device.identity]=DeviceRow(device,false); refreshDeviceList() }
            } }, { id -> onMain {
                if(epoch == generation) { discovered.remove(id); refreshDeviceList() }
            } })
            discoverJob=viewModelScope.launch { delay(60_000); if(epoch == generation) { stopDiscovery();discoveryMessage="等待设备响应，可重新搜索"; refreshDeviceList() } }
        } catch(e: Exception) { state=UiState.Error(dev.tvlink.pair.pairStorageError(e)) }
    }
    fun stopDiscovery() {
        generation++
        discoverJob?.cancel(); discoverJob=null
        runCatching { discovery.stopDiscover() }
    }

    fun connectTo(device: Discovery.Device) {
        if (connectJob?.isActive == true || state is UiState.Success || discovered[device.identity] == null) return
        stopDiscovery()
        val epoch = generation
        val isTrusted = try { trust.findTrusted(device.identity) != null } catch(e: Exception) {state=UiState.Error(dev.tvlink.pair.pairStorageError(e));return}
        val mode = if (isTrusted) "reconnect" else "enroll"
        state = UiState.Connecting(device.name)

        connectJob = viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching { doEnroll(device, mode, epoch) }
            result.onSuccess { r ->
                if(epoch != generation) return@launch
                withContext(Dispatchers.Main) {
                    if(epoch == generation) state = UiState.Success(sessionId = r.sessionId, peerName = r.peerName, sas = r.sas)
                }
            }.onFailure { t ->
                withContext(Dispatchers.Main) { if(epoch == generation) state = UiState.Error(if(t is PairRejectedException) "连接被拒绝或已结束，请重试" else dev.tvlink.pair.pairStorageError(t)) }
            }
        }
    }

    private suspend fun doEnroll(device: Discovery.Device, mode: String, epoch: Long): PairEnrollment.EnrollmentResult {
        check(epoch == generation) { "cancelled" }
        val socket = Socket().also { activeSocket = it }
        if(epoch != generation) {socket.close();throw PairRejectedException("cancelled") }
        var transferred = false
        var ownedIO: PairSocket? = null
        val approval=CompletableDeferred<Boolean>()
        try {
            val io=PairSocket.connect(socket,java.net.InetSocketAddress(device.host,device.port)).also {ownedIO=it}
            val identity = trust.getOrCreateIdentity()
            val signer = trust.signer()
            val phoneName = android.os.Build.MODEL ?: "Phone"

            val result = PairEnrollment.phoneEnroll(
                io = io,
                signer = signer,
                identityPub = identity.publicDer,
                trustStore = trust,
                phoneName = phoneName,
                expectedTvFingerprint = device.identity,
                onSas = { sas ->
                    kotlinx.coroutines.runBlocking { withContext(Dispatchers.Main) {
                        check(epoch == generation) { "cancelled" }
                        sasMatchDeferred=approval;state=UiState.ShowSas(sas,device.name)
                    } }
                },
                onMatch = { _ ->
                    if (mode == "reconnect") {
                        true  // already trusted
                    } else {
                        // Called inside PairEnrollment (not a coroutine body) — use runBlocking bridge
                        kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeoutOrNull(55_000) { approval.await() } } ?: false
                    }
                },
                mode = mode,
            )
            check(epoch == generation && !socket.isClosed) { "cancelled" }
            saveTrust(result,device,mode)
            dev.tvlink.pair.PairedConnection.put(socket,result)
            io.handoff(); transferred = true; activeSocket = null
            return result
        } finally {
            approval.complete(false)
            if(epoch == generation) sasMatchDeferred=null
            if(!transferred) {runCatching {ownedIO?.close()};runCatching {socket.close()}}
        }
    }

    private fun saveTrust(r: PairEnrollment.EnrollmentResult, device: Discovery.Device, mode: String) {
        if (mode == "enroll") {
            trust.saveTrusted(
                TrustedPeer(
                    identity = r.peerIdentityFingerprint,
                    publicKeyDer = r.peerIdentityPub,
                    role = TrustedPeer.Role.TV,
                    displayName = r.peerName,
                    firstPairedAtMs = System.currentTimeMillis(),
                    lastSeenAtMs = System.currentTimeMillis(),
                    lastAddress = device.host,
                )
            )
        } else {
            trust.findTrusted(r.peerIdentityFingerprint)?.let { existing ->
                trust.saveTrusted(
                    existing.copy(
                        lastSeenAtMs = System.currentTimeMillis(),
                        lastAddress = device.host,
                        displayName = r.peerName,
                    )
                )
            }
        }
    }

    fun matchSas() { sasMatchDeferred?.complete(true) }
    fun cancelSas() { reset(); startDiscovery() }

    fun forget(identity: String) {
        runCatching { trust.forget(identity); refreshDeviceList() }.onFailure { state=UiState.Error("配对记录无法读取或保存") }
    }
    fun reset() {
        stopDiscovery()
        sasMatchDeferred?.complete(false); sasMatchDeferred=null
        runCatching { activeSocket?.close() }; activeSocket=null
        connectJob?.cancel(); connectJob=null
        dev.tvlink.pair.PairedConnection.clear()
        state=UiState.Idle
    }
    override fun onCleared() {
        super.onCleared()
        reset()
    }
}
