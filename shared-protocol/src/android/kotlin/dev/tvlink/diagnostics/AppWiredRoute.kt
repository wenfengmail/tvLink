package dev.tvlink.diagnostics

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Process
import dev.tvlink.protocol.WiredSocketRoute
import org.json.JSONObject
import java.net.Socket

/** Project socket and public app-UID LinkProperties only; never selects or binds a network. */
internal object AppWiredRoute {
    fun endpoints(socket: Socket) = synchronized(socket) {
        if (socket.isClosed || !socket.isConnected) null else WiredSocketRoute.Endpoints(
            socket.localAddress?.hostAddress, socket.localPort, socket.inetAddress?.hostAddress, socket.port,
        )
    }

    data class Reading(val proof: WiredSocketRoute.Proof, val json: JSONObject)

    fun read(context: Context, sender: Boolean, socket: Socket) = read(context, sender, endpoints(socket))

    @Suppress("DEPRECATION") // The short, on-demand inventory is available on both API 28 and API 36.
    fun read(context: Context, sender: Boolean, endpoints: WiredSocketRoute.Endpoints?): Reading {
        val begin = LinkTelemetry.clock()
        val links = endpoints?.takeIf { WiredSocketRoute.matches(sender, it) }?.let { pair ->
            runCatching {
                val manager = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching null
                manager.allNetworks.mapNotNull { network ->
                    val properties = manager.getLinkProperties(network) ?: return@mapNotNull null
                    if (properties.linkAddresses.none { it.address.hostAddress == pair.localIp }) return@mapNotNull null
                    val ethernet = manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                    WiredSocketRoute.Link(properties.interfaceName, ethernet)
                }
            }.getOrNull()
        }
        val proof = WiredSocketRoute.prove(sender, endpoints, links)
        return Reading(proof, JSONObject().put("schema", 1).put("uid", Process.myUid())
            .put("status", proof.status.name.lowercase()).put("read_begin", begin).put("read_end", LinkTelemetry.clock())
            .put("local_ip", endpoints?.localIp ?: JSONObject.NULL).put("local_port", endpoints?.localPort ?: JSONObject.NULL)
            .put("peer_ip", endpoints?.peerIp ?: JSONObject.NULL).put("peer_port", endpoints?.peerPort ?: JSONObject.NULL)
            .put("interface", proof.interfaceName ?: JSONObject.NULL).put("ethernet", proof.ethernet ?: JSONObject.NULL))
    }
}
