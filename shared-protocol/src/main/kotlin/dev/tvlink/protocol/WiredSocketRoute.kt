package dev.tvlink.protocol

/** PROBE-013 observation only. A matching endpoint is not authentication or a network bind. */
object WiredSocketRoute {
    const val PHONE_IP = "192.168.31.80"
    const val INTERFACE = "eth0"

    data class Endpoints(val localIp: String?, val localPort: Int, val peerIp: String?, val peerPort: Int)
    data class Link(val interfaceName: String?, val ethernet: Boolean?)
    enum class Status { VERIFIED, SOCKET_UNAVAILABLE, UNEXPECTED_ENDPOINTS, NETWORK_UNAVAILABLE, AMBIGUOUS_NETWORK, NOT_ETHERNET }
    data class Proof(val status: Status, val interfaceName: String? = null, val ethernet: Boolean? = null)

    fun matches(sender: Boolean, endpoints: Endpoints): Boolean {
        val local = if (sender) PHONE_IP else DiagnosticLoad.TV_IP
        val peer = if (sender) DiagnosticLoad.TV_IP else PHONE_IP
        return endpoints.localIp == local && endpoints.peerIp == peer &&
            endpoints.localPort in 1..65535 && endpoints.peerPort in 1..65535 &&
            (if (sender) endpoints.peerPort else endpoints.localPort) == SecureLink.PORT
    }

    /** Links must be the public app-UID links bearing the exact socket's local IPv4 address. */
    fun prove(sender: Boolean, endpoints: Endpoints?, links: List<Link>?): Proof {
        if (endpoints == null) return Proof(Status.SOCKET_UNAVAILABLE)
        if (!matches(sender, endpoints)) return Proof(Status.UNEXPECTED_ENDPOINTS)
        if (links.isNullOrEmpty()) return Proof(Status.NETWORK_UNAVAILABLE)
        val link = links.singleOrNull() ?: return Proof(Status.AMBIGUOUS_NETWORK)
        val status = when {
            link.interfaceName.isNullOrEmpty() || link.ethernet == null -> Status.NETWORK_UNAVAILABLE
            link.interfaceName == INTERFACE && link.ethernet -> Status.VERIFIED
            else -> Status.NOT_ETHERNET
        }
        return Proof(status, link.interfaceName, link.ethernet)
    }
}
