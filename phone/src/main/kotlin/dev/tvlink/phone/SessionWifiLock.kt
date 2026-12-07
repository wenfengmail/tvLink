package dev.tvlink.phone

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import dev.tvlink.diagnostics.SessionDebug
import java.net.Socket
import org.json.JSONObject

/** Public WifiLock API only; held is not proof that firmware low latency mode is active. */
internal class SessionWifiLock(private val context: Context?, private val debug: SessionDebug?,
    private val explicitRequested: Boolean = false) {
    private var routeVerified = false
    private val lease = SessionWifiLease(object : SessionWifiLease.Backend {
        private var lock: WifiManager.WifiLock? = null
        override fun acquire() {
            check(Build.VERSION.SDK_INT >= 29)
            val manager = context!!.applicationContext.getSystemService(WifiManager::class.java)
            lock = manager.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "tvLink:session-low-latency")
            lock!!.setReferenceCounted(false)
            lock!!.acquire()
        }
        override fun release() { lock?.let { if (it.isHeld) it.release() } }
        override fun held() = lock?.isHeld == true
    })
    @Suppress("DEPRECATION")
    @Synchronized fun authenticated(socket: Socket, normalPair: Boolean, current: () -> Boolean) {
        if (!BuildConfig.DEBUG || !explicitRequested || !normalPair) return
        val result = runCatching {
            val manager = context!!.applicationContext.getSystemService(ConnectivityManager::class.java)
            val matches = manager.allNetworks.filter { network ->
                manager.getLinkProperties(network)?.linkAddresses?.any { it.address == socket.localAddress } == true
            }
            val network = matches.singleOrNull()
            val caps = network?.let(manager::getNetworkCapabilities)
            val wifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            val vpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            routeVerified = wifi && !vpn && caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == false &&
                !manager.getLinkProperties(network!!)?.interfaceName.isNullOrEmpty()
            lease.acquire(SessionWifiLease.Gate(BuildConfig.DEBUG, true, true, current(), routeVerified, vpn,
                Build.VERSION.SDK_INT), current)
        }.getOrNull()
        record("wifi_lock_acquire", result ?: SessionWifiLease.Result(0, 2, 0, 0))
        if (result?.acquireRc == 2 && result.requested == 1) record("wifi_lock_release", result)
    }
    @Synchronized fun close() { lease.close()?.let { record("wifi_lock_release", it) } }
    private fun record(name: String, result: SessionWifiLease.Result) {
        runCatching { debug?.record(name, 0, JSONObject().put("requested", result.requested)
            .put("acquireRc", result.acquireRc).put("held", result.held).put("SDK", Build.VERSION.SDK_INT)
            .put("routeVerified", if (routeVerified) 1 else 0).put("closeReleased", result.closeReleased)) }
    }
}
