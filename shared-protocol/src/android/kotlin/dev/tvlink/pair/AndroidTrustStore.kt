package dev.tvlink.pair

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec

/** Android-backed TrustStore:
 *  - Identity keypair lives in AndroidKeyStore (non-exportable ECDSA P-256)
 *  - Trust records encrypted with AndroidKeyStore AES-256-GCM key
 *  - Public key material is public-by-nature; only the trust list integrity is guarded
 *
 *  Context is required on Android. On JVM tests we use InMemoryTrustStore. */
class AndroidTrustStore(private val context: Context) : TrustStore {

    companion object {
        private const val KEYSTORE = "AndroidKeyStore"
        private const val IDENTITY_ALIAS = "tvlink_identity_p256"
        private const val TRUST_GCM_ALIAS = "tvlink_trust_aes_gcm"
        private const val PREFS_NAME = "tvlink_trust"
        private const val KEY_TRUSTED_JSON = "trusted_json_v1"
        private const val KEY_IDENTITY_CREATED = "identity_created_v1"

        private fun b64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
        private fun b64(s: String): ByteArray = Base64.decode(s, Base64.NO_WRAP)
    }

    private val keystore: KeyStore by lazy {
        KeyStore.getInstance(KEYSTORE).apply { load(null) }
    }
    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    // =========================================================================
    //  Identity — backed by AndroidKeyStore, non-exportable private key
    // =========================================================================

    override fun getOrCreateIdentity(): IdentityRecord {
        if (!keystore.containsAlias(IDENTITY_ALIAS)) {
            check(!prefs.contains(KEY_TRUSTED_JSON) && !prefs.getBoolean(KEY_IDENTITY_CREATED, false)) { "identity_key_missing" }
            generateIdentityInKeyStore()
            check(prefs.edit().putBoolean(KEY_IDENTITY_CREATED, true).commit()) { "trust_commit_failed" }
        }
        if (!keystore.containsAlias(TRUST_GCM_ALIAS)) {
            check(!prefs.contains(KEY_TRUSTED_JSON)) { "trust_key_missing" }
            generateGcmKey()
        }
        val entry = keystore.getEntry(IDENTITY_ALIAS, null) as KeyStore.PrivateKeyEntry
        val pub = entry.certificate.publicKey
        require(pub.format == "X.509")
        return IdentityRecord(
            publicDer = pub.encoded,
            privateRef = IDENTITY_ALIAS,  // opaque reference to AndroidKeyStore alias
        )
    }

    private fun generateIdentityInKeyStore() {
        val kpg = KeyPairGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_EC, KEYSTORE
        )
        val spec = KeyGenParameterSpec.Builder(
            IDENTITY_ALIAS,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
        ).apply {
            setAlgorithmParameterSpec(java.security.spec.ECGenParameterSpec("secp256r1"))
            setDigests(KeyProperties.DIGEST_SHA256)
            // Non-exportable by default on AndroidKeyStore — good
        }.build()
        kpg.initialize(spec)
        kpg.generateKeyPair()

    }

    private fun generateGcmKey() {
        // Generate only when no encrypted trust records exist.
        val kg = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, KEYSTORE
        )
        val aesSpec = KeyGenParameterSpec.Builder(
            TRUST_GCM_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        ).apply {
            setKeySize(256)
            setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        }.build()
        kg.init(aesSpec)
        kg.generateKey()
    }

    /** AndroidSigner uses AndroidKeyStore to sign — private key remains in AndroidKeyStore; hardware backing is unverified. */
    fun signer(): PairCrypto.Signer {
        val entry = keystore.getEntry(IDENTITY_ALIAS, null) as KeyStore.PrivateKeyEntry
        return object : PairCrypto.Signer {
            private val priv: PrivateKey = entry.privateKey
            override fun sign(data: ByteArray): ByteArray {
                val sig = java.security.Signature.getInstance("SHA256withECDSA")
                sig.initSign(priv)
                sig.update(data)
                return sig.sign()
            }
        }
    }

    // =========================================================================
    //  Trust records — AES-256-GCM encrypted
    // =========================================================================

    override fun listTrusted(): List<TrustedPeer> {
        val json = prefs.getString(KEY_TRUSTED_JSON, null) ?: return emptyList()
        return TrustRecordReader.read(
            decrypt = { decryptIfNeeded(b64(json)) },
            parse = { text: String ->
                // String overload is required: Android's Object overload turns bytes into numbers.
                val arr = JSONArray(text)
                check(arr.length() <= TrustRecordReader.MAX_PEERS) { "trust_limit" }
                (0 until arr.length()).map { i -> peerFromJson(arr.getJSONObject(i)) }
            },
        )
    }

    override fun findTrusted(identity: String): TrustedPeer? =
        listTrusted().firstOrNull { it.identity == identity }

    override fun saveTrusted(peer: TrustedPeer) {
        TrustRecordReader.validatePeer(peer)
        val current = listTrusted().filter { it.identity != peer.identity }.toMutableList()
        current.add(peer)
        require(current.size <= 128) { "trust_limit" }
        val json = JSONArray().apply {
            current.forEach { put(peerToJson(it)) }
        }.toString()
        val encrypted = encrypt(json.toByteArray(Charsets.UTF_8))
        check(prefs.edit().putString(KEY_TRUSTED_JSON, b64(encrypted)).commit()) { "trust_commit_failed" }
    }

    override fun forget(identity: String) {
        val remaining = listTrusted().filter { it.identity != identity }
        val json = JSONArray().apply {
            remaining.forEach { put(peerToJson(it)) }
        }.toString()
        val encrypted = encrypt(json.toByteArray(Charsets.UTF_8))
        check(prefs.edit().putString(KEY_TRUSTED_JSON, b64(encrypted)).commit()) { "trust_commit_failed" }
    }

    // =========================================================================
    //  AES-256-GCM helpers — key lives in AndroidKeyStore, we use IV=zero pad
    //  with the provider-generated random IV alongside ciphertext in the encoded form.
    //  Encoded format: u16 ivLen || iv || u16 ciphertextLen || ciphertext+tag
    // =========================================================================

    private fun getGcmKey(): SecretKey {
        check(keystore.containsAlias(TRUST_GCM_ALIAS)) { "trust_key_missing" }
        val entry = keystore.getEntry(TRUST_GCM_ALIAS, null) as KeyStore.SecretKeyEntry
        return entry.secretKey
    }

    private fun encrypt(plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getGcmKey())
        val iv = cipher.iv  // random 12-byte GCM nonce from AndroidKeyStore provider
        require(iv.size == 12 && plaintext.size <= 65519) { "trust_length_invalid" }
        val ciphertext = cipher.doFinal(plaintext)
        // Encode: [ivLen:2B big-endian][iv][ciphertextLen:2B big-endian][ciphertext]
        val out = ByteArray(2 + iv.size + 2 + ciphertext.size)
        out[0] = (iv.size shr 8).toByte(); out[1] = iv.size.toByte()
        System.arraycopy(iv, 0, out, 2, iv.size)
        val off = 2 + iv.size
        out[off] = (ciphertext.size shr 8).toByte(); out[off + 1] = ciphertext.size.toByte()
        System.arraycopy(ciphertext, 0, out, off + 2, ciphertext.size)
        return out
    }

    private fun decryptIfNeeded(payload: ByteArray): ByteArray {
        require(payload.size in 32..65551) { "trust_length_invalid" }
        fun u16(off: Int) = ((payload[off].toInt() and 255) shl 8) or (payload[off+1].toInt() and 255)
        require(u16(0) == 12) { "trust_iv_invalid" }
        val length = u16(14)
        require(length >= 16 && payload.size == 16 + length) { "trust_length_invalid" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getGcmKey(), GCMParameterSpec(128,payload.copyOfRange(2,14)))
        return cipher.doFinal(payload.copyOfRange(16,payload.size))
    }

    // =========================================================================
    //  JSON (de)serialization for TrustedPeer
    // =========================================================================

    private fun peerToJson(p: TrustedPeer) = JSONObject().apply {
        put("id", p.identity)
        put("pub", b64(p.publicKeyDer))
        put("role", p.role.name)
        put("name", p.displayName)
        put("first", p.firstPairedAtMs)
        put("seen", p.lastSeenAtMs)
        put("addr", p.lastAddress ?: "")
    }

    private fun peerFromJson(o: JSONObject): TrustedPeer {
        val pub = b64(o.getString("pub"))
        return TrustedPeer(
        identity = o.getString("id"),
        publicKeyDer = pub,
        role = TrustRecordReader.parseRole(o.getString("role")),
        displayName = o.getString("name"),
        firstPairedAtMs = o.getLong("first"),
        lastSeenAtMs = o.getLong("seen"),
        lastAddress = o.optString("addr").ifEmpty { null },
    )
    }
}
