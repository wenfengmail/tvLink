package dev.tvlink.pair

/** Persistence contract for the device's own long-term identity and the set of trusted peers.
 *  Android implementation backs the private key with AndroidKeyStore (non-exportable) and
 *  uses SharedPreferences / encrypted file for trust records.
 *  JVM tests use an in-memory implementation. */
interface TrustStore {

    /** Retrieve or lazily create this device's identity keypair.
     *  Returns (publicDer, privateRef). On Android privateRef = KeyStore alias. */
    fun getOrCreateIdentity(): IdentityRecord

    /** All currently trusted peers (TVs we've paired with / phones that paired with us). */
    fun listTrusted(): List<TrustedPeer>

    /** Find a trusted peer by identity fingerprint (32 hex chars). */
    fun findTrusted(identity: String): TrustedPeer?

    /** Add or update a trusted peer record. */
    fun saveTrusted(peer: TrustedPeer)

    /** Remove a single trusted peer. */
    fun forget(identity: String)
}

data class IdentityRecord(
    val publicDer: ByteArray,
    /** Reference to the private key — opaque string on Android (KeyStore alias), raw bytes in JVM test impl. */
    val privateRef: String,
) {
    val fingerprint: String by lazy { PairCrypto.identityFingerprint(publicDer) }

    override fun equals(other: Any?) = other is IdentityRecord &&
        publicDer.contentEquals(other.publicDer) && privateRef == other.privateRef

    override fun hashCode() = fingerprint.hashCode()
}

data class TrustedPeer(
    val identity: String,     // 32-char fingerprint of peer public key
    val publicKeyDer: ByteArray,
    val role: Role,            // PHONE or TV — on receiver this tells us if the peer is a phone
    val displayName: String,   // user-editable label, initially from discovery
    val firstPairedAtMs: Long,
    val lastSeenAtMs: Long,
    val lastAddress: String?,  // last IP we saw this peer at; informational, never auto-authorizes
) {
    enum class Role { PHONE, TV }

    override fun equals(other: Any?) = other is TrustedPeer && identity == other.identity
    override fun hashCode() = identity.hashCode()
}
