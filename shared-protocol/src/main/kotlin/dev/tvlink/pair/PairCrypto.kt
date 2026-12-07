package dev.tvlink.pair

import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** JVM-portable primitives for pair identity, ECDH, HKDF key derivation, ECDSA signatures,
 *  and the canonical handshake transcript. Android-side Keystore persistence wraps these;
 *  tests run plain JVM. All crypto constants are 256-bit aligned (P-256 curves, 32-byte nonces). */
object PairCrypto {

    private val random = java.security.SecureRandom()
    const val NONCE_BYTES = 32
    const val MAX_PUB_DER = 256
    const val MAX_SIG = 256
    const val MAX_NAME = 128
    const val MAX_MODE = 16

    // ---- Identity keypair generation (P-256) ----

    /** Generate a long-term P-256 identity keypair. Returns (private bytes PKCS8 DER, public bytes X509 DER).
     *  On Android the private bytes should not be used directly — AndroidKeyStore stores its own private key. */
    fun generateIdentity(): IdentityKeyMaterial {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(java.security.spec.ECGenParameterSpec("secp256r1"), random)
        val pair = kpg.generateKeyPair()
        return IdentityKeyMaterial(
            privatePkcs8 = pair.private.encoded,
            publicX509 = pair.public.encoded,
        )
    }

    /** Generate an ephemeral P-256 keypair for one session. */
    fun generateEphemeral(): IdentityKeyMaterial {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(java.security.spec.ECGenParameterSpec("secp256r1"), random)
        val pair = kpg.generateKeyPair()
        return IdentityKeyMaterial(
            privatePkcs8 = pair.private.encoded,
            publicX509 = pair.public.encoded,
        )
    }

    data class IdentityKeyMaterial(
        val privatePkcs8: ByteArray,
        val publicX509: ByteArray,
    ) {
        val fingerprint: String by lazy { identityFingerprint(publicX509) }
        override fun equals(other: Any?) = other is IdentityKeyMaterial &&
            privatePkcs8.contentEquals(other.privatePkcs8) && publicX509.contentEquals(other.publicX509)
        override fun hashCode() = fingerprint.hashCode()
    }

    /** SHA-256 of the X509 DER public key, first 16 bytes hex-encoded = 32-char stable identity. */
    fun identityFingerprint(publicKeyDer: ByteArray): String {
        require(publicKeyDer.isNotEmpty() && publicKeyDer.size <= MAX_PUB_DER)
        val hash = MessageDigest.getInstance("SHA-256").digest(publicKeyDer)
        return hash.copyOf(16).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /** Parse an X509 DER-encoded P-256 public key. */
    fun parsePublicKey(x509Der: ByteArray): ECPublicKey {
        require(x509Der.isNotEmpty() && x509Der.size <= MAX_PUB_DER)
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(x509Der))
        require(key is ECPublicKey) { "Not an EC public key" }
        val params = java.security.AlgorithmParameters.getInstance("EC").apply {
            init(java.security.spec.ECGenParameterSpec("secp256r1"))
        }.getParameterSpec(java.security.spec.ECParameterSpec::class.java)
        require(key.params.curve == params.curve && key.params.generator == params.generator &&
            key.params.order == params.order && key.params.cofactor == params.cofactor &&
            key.encoded.contentEquals(x509Der)) { "invalid_p256" }
        val prime=(params.curve.field as java.security.spec.ECFieldFp).p
        val x=key.w.affineX;val y=key.w.affineY
        require(x.signum() >= 0 && y.signum() >= 0 && x < prime && y < prime &&
            y.multiply(y).mod(prime) == x.multiply(x).multiply(x).add(params.curve.a.multiply(x)).add(params.curve.b).mod(prime)) { "invalid_p256_point" }
        return key
    }

    /** Parse a PKCS8 DER-encoded P-256 private key. */
    fun parsePrivateKey(pkcs8Der: ByteArray): ECPrivateKey {
        require(pkcs8Der.isNotEmpty() && pkcs8Der.size <= 4096)
        val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(pkcs8Der))
        require(key is ECPrivateKey) { "Not an EC private key" }
        return key
    }

    // ---- Ephemeral ECDH secret ----

    /** Compute the ECDH shared secret between our ephemeral private key and peer's ephemeral public key. */
    fun ecdhSecret(myPrivatePkcs8: ByteArray, peerPublicX509: ByteArray): ByteArray {
        val myPriv = parsePrivateKey(myPrivatePkcs8)
        val peerPub = parsePublicKey(peerPublicX509)
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(myPriv)
        ka.doPhase(peerPub, true)
        return ka.generateSecret()
    }

    // ---- HKDF (RFC 5869) ----

    /** HKDF-Extract: PRK = HMAC-SHA256(salt, IKM). Used to turn the raw ECDH secret into a pseudorandom key. */
    fun hkdfExtract(salt: ByteArray, ikm: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        return mac.doFinal(ikm)
    }

    /** HKDF-Expand: T(i) = HMAC-SHA256(PRK, T(i-1) || info || i_byte). Returns first L bytes of final T.
     *  i=1 single round is enough for our needs (256-bit PRK, ≤256-bit output). */
    fun hkdfExpand(prk: ByteArray, info: ByteArray, lengthBytes: Int): ByteArray {
        require(lengthBytes in 1..32)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(info)
        mac.update(1.toByte())
        val t1 = mac.doFinal()
        return t1.copyOf(lengthBytes)
    }

    /** Derive a domain-bound session key from ECDH secret.
     *  HKDF(salt=zero or fixed tag, IKM=ecdh) → PRK, then Expand(info=domainLabel||0x00||sessionTranscriptHash, L=16).
     *  This guarantees direction/domain/session separation in one canonical derivation — no discarded doFinal. */
    fun deriveSessionKey(ecdhSecret: ByteArray, domainLabel: String, sessionTranscriptHash: ByteArray): ByteArray {
        require(sessionTranscriptHash.size == 32)
        val prk = hkdfExtract(ByteArray(32), ecdhSecret)  // zero salt
        val info = byteArrayOf(*domainLabel.toByteArray(Charsets.US_ASCII), 0x00, *sessionTranscriptHash)
        return hkdfExpand(prk, info, 16)
    }

    /** Same but returns full 32-byte key (used for SecureLink session-code input). */
    fun deriveFullSessionKey(ecdhSecret: ByteArray, domainLabel: String, sessionTranscriptHash: ByteArray): ByteArray {
        require(sessionTranscriptHash.size == 32)
        val prk = hkdfExtract(ByteArray(32), ecdhSecret)
        val info = byteArrayOf(*domainLabel.toByteArray(Charsets.US_ASCII), 0x00, *sessionTranscriptHash)
        return hkdfExpand(prk, info, 32)
    }

    // ---- Signer: abstract ECDSA-SHA256 signing (used for identity signatures in handshake) ----

    /** Signer abstracts over where the identity private key lives.
     *  JVMPlainSigner wraps a raw PKCS8 DER private key (used in tests).
     *  AndroidKeystoreSigner wraps a KeyStore alias with non-exportable private key. */
    interface Signer {
        /** Sign the given bytes with SHA256withECDSA over this signer's identity private key. */
        fun sign(data: ByteArray): ByteArray
    }

    class JvmPlainSigner(private val privatePkcs8: ByteArray) : Signer {
        override fun sign(data: ByteArray): ByteArray {
            val priv = parsePrivateKey(privatePkcs8)
            val sig = Signature.getInstance("SHA256withECDSA")
            sig.initSign(priv, random)
            sig.update(data)
            return sig.sign()
        }
    }

    /** Verify an ECDSA-SHA256 signature over data produced by peerPublicKey. */
    fun verifySignature(peerPublicKey: PublicKey, data: ByteArray, signature: ByteArray): Boolean {
        require(signature.isNotEmpty() && signature.size <= MAX_SIG)
        require(data.isNotEmpty())
        return runCatching {
            val sig = Signature.getInstance("SHA256withECDSA")
            sig.initVerify(peerPublicKey)
            sig.update(data)
            sig.verify(signature)
        }.getOrDefault(false)
    }

    // ---- Canonical transcript (both sides build identical bytes) ----
    //
    //  transcript =
    //    version (u8)
    //    mode: 'enroll' or 'reconnect' (padded u8)
    //    phoneIdentityPub (length-prefixed)
    //    phoneEphPub       (length-prefixed)
    //    phoneNonce (32)
    //    tvIdentityPub     (length-prefixed)
    //    tvEphPub          (length-prefixed)
    //    tvNonce (32)
    //    phoneName (length-prefixed UTF-8)
    //    tvName    (length-prefixed UTF-8)
    //
    //  Encoding: every variable-length field is written via bounded-write(byte[]):
    //    if size > MAX → reject; write(u32 big-endian size); write(bytes).
    //  No 33/71/82 hardcoded cuts. No order differences. phone always first.

    data class TranscriptParts(
        val phoneIdentityPub: ByteArray,
        val phoneEphPub: ByteArray,
        val phoneNonce: ByteArray,
        val tvIdentityPub: ByteArray,
        val tvEphPub: ByteArray,
        val tvNonce: ByteArray,
        val phoneName: ByteArray,
        val tvName: ByteArray,
        val mode: String = "enroll",
    ) {
        override fun equals(other: Any?) = other is TranscriptParts &&
            phoneIdentityPub.contentEquals(other.phoneIdentityPub) &&
            phoneEphPub.contentEquals(other.phoneEphPub) &&
            phoneNonce.contentEquals(other.phoneNonce) &&
            tvIdentityPub.contentEquals(other.tvIdentityPub) &&
            tvEphPub.contentEquals(other.tvEphPub) &&
            tvNonce.contentEquals(other.tvNonce) &&
            phoneName.contentEquals(other.phoneName) &&
            tvName.contentEquals(other.tvName) &&
            mode == other.mode
        override fun hashCode() = sha256(transcriptToBytes(this)).contentHashCode()
    }

    /** Build the identical canonical byte representation that both sides hash and sign.
     *  phone fields always come first — this is the single source of truth. */
    fun transcriptToBytes(p: TranscriptParts): ByteArray {
        val out = java.io.ByteArrayOutputStream(1024)
        // version
        out.write(byteArrayOf(1))
        // mode
        val modeBytes = p.mode.toByteArray(Charsets.US_ASCII)
        require(modeBytes.isNotEmpty() && modeBytes.size <= MAX_MODE)
        boundedWrite(out, modeBytes, MAX_MODE)
        // phone
        boundedWrite(out, p.phoneIdentityPub, MAX_PUB_DER)
        boundedWrite(out, p.phoneEphPub, MAX_PUB_DER)
        require(p.phoneNonce.size == NONCE_BYTES)
        out.write(p.phoneNonce)
        boundedWrite(out, p.tvIdentityPub, MAX_PUB_DER)
        boundedWrite(out, p.tvEphPub, MAX_PUB_DER)
        require(p.tvNonce.size == NONCE_BYTES)
        out.write(p.tvNonce)
        boundedWrite(out, p.phoneName, MAX_NAME)
        boundedWrite(out, p.tvName, MAX_NAME)
        return out.toByteArray()
    }

    private fun boundedWrite(out: java.io.ByteArrayOutputStream, data: ByteArray, max: Int) {
        require(data.size in 0..max) { "Field too big (${data.size} > $max)" }
        out.write(byteArrayOf(
            (data.size shr 24).toByte(),
            (data.size shr 16).toByte(),
            (data.size shr 8).toByte(),
            data.size.toByte(),
        ))
        out.write(data)
    }

    // ---- SAS: short authentication string, computed by BOTH sides over transcript bytes + ECDH hash ----

    /** 6-digit decimal SAS = first 24 bits of SHA-256( transcriptBytes || sha256(ecdhSecret) ), 0-padded.
     *  Both sides compute the same value — we never trust the SAS string from the other side;
     *  we show our own locally computed SAS. */
    fun computeSas(transcriptBytes: ByteArray, ecdhSecret: ByteArray): String {
        val secretHash = sha256(ecdhSecret)
        val combined = byteArrayOf(*transcriptBytes, *secretHash)
        val hash = MessageDigest.getInstance("SHA-256").digest(combined)
        val value = ((hash[0].toInt() and 0xff) shl 16) or
            ((hash[1].toInt() and 0xff) shl 8) or
            (hash[2].toInt() and 0xff)
        val six = value % 1_000_000
        return "%06d".format(six)
    }

    // ---- Commit hash: binds ephemeral pub + nonce before hello to prevent post-hoc key picking ----

    /** HMAC-SHA256("tvlink-eph-commit", ephPub || myNonce). Phone sends this commit in an initial COMMIT frame;
     *  TV stores it, phone reveals hello (ephPub + nonce), TV re-derives commit and compares. */
    fun computeCommit(ephPub: ByteArray, myNonce: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(sha256(ByteArray(0)), "HmacSHA256"))  // zero key — HMAC with zero key = SHA256-like
        // Actually use a fixed key tag so both sides get the same result
        val commitKey = "tvlink-eph-commit-v1".toByteArray(Charsets.US_ASCII)
        val realMac = Mac.getInstance("HmacSHA256")
        realMac.init(SecretKeySpec(commitKey, "HmacSHA256"))
        realMac.update(ephPub)
        realMac.update(myNonce)
        return realMac.doFinal()
    }

    // ---- HMAC helper ----

    fun hmac(key: ByteArray, domain: String, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        mac.update(domain.toByteArray(Charsets.US_ASCII))
        mac.update(0.toByte())
        mac.update(data)
        return mac.doFinal()
    }

    // ---- Session nonce ----

    fun newSessionNonce(): ByteArray = ByteArray(NONCE_BYTES).also(random::nextBytes)
    fun randomBytes(n: Int): ByteArray = ByteArray(n).also(random::nextBytes)
    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)
    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    /** Canonical SecureLink session-code derivation — binds ECDH secret, transcript hash, and role domain. */
    fun deriveSecureLinkCode(ecdhSecret: ByteArray, transcriptHash: ByteArray, role: String): ByteArray {
        val domain = "tvlink securelink code v1"
        return deriveFullSessionKey(ecdhSecret, "$domain $role", transcriptHash).copyOf(16)
    }
}
