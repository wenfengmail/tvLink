package dev.tvlink.pair

/** Discovery service contract. Bounded identity-only, no secret broadcast. */
interface Discovery {

    data class Device(
        val identity: String,      // 32 char fingerprint
        val name: String,           // human-readable name from service info
        val host: String,           // IPv4 dotted-quad
        val port: Int,              // enrollment TCP port (default 47260)
        val publicKeyDer: ByteArray,// raw DER pubkey — identity matches
    )

    /** Register this device for discovery on the LAN (TV-side). */
    fun advertise(identity: String, name: String, port: Int)

    /** Unregister advertisement. */
    fun stopAdvertise()

    /** Start discovering peers matching our service type (phone-side).
     *  Returns a flow-like callback bounded to [timeoutMs]. */
    fun discover(timeoutMs: Int, onFound: (Device) -> Unit, onLost: (identity: String) -> Unit)

    /** Cancel any in-progress discovery. */
    fun stopDiscover()

    companion object {
        const val SERVICE_TYPE = "_tvlink._tcp."
        const val ENROLL_PORT = 47260
    }
}
