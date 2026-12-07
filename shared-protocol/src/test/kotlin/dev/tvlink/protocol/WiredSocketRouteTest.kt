package dev.tvlink.protocol

import dev.tvlink.protocol.WiredSocketRoute.Endpoints
import dev.tvlink.protocol.WiredSocketRoute.Link
import dev.tvlink.protocol.WiredSocketRoute.Status
import org.junit.Assert.*
import org.junit.Test

class WiredSocketRouteTest {
    private val phone = Endpoints("192.168.31.80", 12345, "192.168.31.232", SecureLink.PORT)
    private val tv = Endpoints(phone.peerIp, phone.peerPort, phone.localIp, phone.localPort)
    private val ethernet = listOf(Link("eth0", true))

    @Test fun `verified only on the exact tuple in the endpoint role`() {
        assertEquals(Status.VERIFIED, WiredSocketRoute.prove(true, phone, ethernet).status)
        assertEquals(Status.VERIFIED, WiredSocketRoute.prove(false, tv, ethernet).status)
        assertEquals(Status.UNEXPECTED_ENDPOINTS, WiredSocketRoute.prove(true, tv, ethernet).status)
        assertEquals(Status.UNEXPECTED_ENDPOINTS, WiredSocketRoute.prove(true, phone.copy(localIp = "192.168.31.32"), ethernet).status)
        assertEquals(Status.UNEXPECTED_ENDPOINTS, WiredSocketRoute.prove(true, phone.copy(peerPort = 1), ethernet).status)
        assertEquals(Status.UNEXPECTED_ENDPOINTS, WiredSocketRoute.prove(false, tv.copy(peerPort = 0), ethernet).status)
    }

    @Test fun `missing socket fields and network capability fail closed`() {
        assertEquals(Status.SOCKET_UNAVAILABLE, WiredSocketRoute.prove(true, null, ethernet).status)
        assertEquals(Status.UNEXPECTED_ENDPOINTS, WiredSocketRoute.prove(true, phone.copy(localIp = null), ethernet).status)
        for (links in listOf(null, emptyList(), listOf(Link(null, true)), listOf(Link("eth0", null)))) {
            assertEquals(Status.NETWORK_UNAVAILABLE, WiredSocketRoute.prove(true, phone, links).status)
        }
    }

    @Test fun `wifi aliases and ambiguous address ownership are not wired proof`() {
        for (link in listOf(Link("wlan0", false), Link("eth0", false), Link("wlan0", true))) {
            assertEquals(Status.NOT_ETHERNET, WiredSocketRoute.prove(true, phone, listOf(link)).status)
        }
        assertEquals(Status.AMBIGUOUS_NETWORK, WiredSocketRoute.prove(true, phone, ethernet + Link("wlan0", false)).status)
        assertEquals(Status.AMBIGUOUS_NETWORK, WiredSocketRoute.prove(true, phone, ethernet + ethernet).status)
    }
}
