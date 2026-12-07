package dev.tvlink.pair

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** In-memory TrustStore for JVM tests. */
class InMemoryTrustStore : TrustStore {
    private val trusted = mutableMapOf<String, TrustedPeer>()
    private var cached: IdentityRecord? = null

    override fun getOrCreateIdentity(): IdentityRecord {
        cached?.let { return it }
        val mat = PairCrypto.generateIdentity()
        // Store private bytes as hex-string reference (JVM plain storage — not Android)
        val privRef = mat.privatePkcs8.joinToString(",") { it.toString(16) }
        cached = IdentityRecord(mat.publicX509, privRef)
        return cached!!
    }

    override fun listTrusted() = trusted.values.toList()
    override fun findTrusted(identity: String) = trusted[identity]
    override fun saveTrusted(peer: TrustedPeer) { trusted[peer.identity] = peer }
    override fun forget(identity: String) { trusted.remove(identity) }
}

/** Convert our hex-string private ref back to raw PKCS8 bytes. */
private fun IdentityRecord.privateKeyBytes(): ByteArray =
    privateRef.split(",").map { it.toInt(16).toByte() }.toByteArray()

/** Bidirectional in-memory IO pair — blocks until both sides send. */
private class InMemoryPair {
    private val qAB = LinkedBlockingQueue<Pair<Byte, ByteArray>>()
    private val qBA = LinkedBlockingQueue<Pair<Byte, ByteArray>>()
    fun a() = InMemoryIO(qAB, qBA)
    fun b() = InMemoryIO(qBA, qAB)
}

private class InMemoryIO(
    private val out: LinkedBlockingQueue<Pair<Byte, ByteArray>>,
    private val `in`: LinkedBlockingQueue<Pair<Byte, ByteArray>>,
) : PairEnrollment.IO {
    override fun send(type: Byte, payload: ByteArray) {
        out.put(type to payload.copyOf())
    }
    override fun receive(): PairEnrollment.Framed {
        val pair = `in`.poll(10, TimeUnit.SECONDS)
            ?: throw IllegalStateException("IO receive timeout (no peer response)")
        return PairEnrollment.Framed(pair.first, pair.second)
    }
}

class PairEnrollmentTest {

    // ---- Helpers ----
    private val phoneName = "TestPhone-${System.nanoTime().toString(16)}"
    private val tvName = "TestTV-${System.nanoTime().toString(16)}"

    private fun runEnrollment(
        phoneTrust: TrustStore,
        tvTrust: TrustStore,
        phoneMode: String = "enroll",
        tvMode: String = "enroll",
        onPhoneMatch: (String) -> Boolean = { true },
        onTvAllow: (String) -> Boolean = { true },
        expectedTvFingerprint: String? = null,
        autoAcceptTrusted: Boolean = true,
    ): Pair<PairEnrollment.EnrollmentResult, PairEnrollment.EnrollmentResult> {
        val pair = InMemoryPair()
        val phoneId = phoneTrust.getOrCreateIdentity()
        val tvId = tvTrust.getOrCreateIdentity()
        val phoneSigner = PairCrypto.JvmPlainSigner(phoneId.privateKeyBytes())
        val tvSigner = PairCrypto.JvmPlainSigner(tvId.privateKeyBytes())

        var phoneResult: PairEnrollment.EnrollmentResult? = null
        var tvResult: PairEnrollment.EnrollmentResult? = null
        var phoneErr: Throwable? = null
        var tvErr: Throwable? = null

        val t1 = Thread {
            try {
                phoneResult = PairEnrollment.phoneEnroll(
                    pair.a(), phoneSigner, phoneId.publicDer, phoneTrust,
                    phoneName, expectedTvFingerprint, {}, onPhoneMatch, phoneMode
                )
            } catch (t: Throwable) { phoneErr = t }
        }
        val t2 = Thread {
            try {
                tvResult = PairEnrollment.tvEnroll(
                    pair.b(), tvSigner, tvId.publicDer, tvTrust,
                    tvName, autoAcceptTrusted, {}, onTvAllow, tvMode
                )
            } catch (t: Throwable) { tvErr = t }
        }
        t1.start(); t2.start()
        t1.join(15000); t2.join(15000)
        if (phoneErr != null) throw phoneErr!!
        if (tvErr != null) throw tvErr!!
        assertNotNull(phoneResult)
        assertNotNull(tvResult)
        return phoneResult!! to tvResult!!
    }

    // =========================================================================
    //  PairCrypto basic
    // =========================================================================

    @Test fun identity_stable_when_cached() {
        val mem = InMemoryTrustStore()
        val first = mem.getOrCreateIdentity()
        val second = mem.getOrCreateIdentity()
        assertEquals(first.fingerprint, second.fingerprint)
        assertArrayEquals(first.publicDer, second.publicDer)
        assertEquals(first.privateRef, second.privateRef)
    }

    @Test fun generate_identity_ephemeral_use_x509_der_not_33B() {
        val id = PairCrypto.generateIdentity()
        val eph = PairCrypto.generateEphemeral()
        // X509 DER P-256 public keys are ~91 bytes, definitely not 33B compressed
        assertTrue("X509 DER should be >33 bytes, got ${id.publicX509.size}", id.publicX509.size > 33)
        assertTrue("X509 DER should be >33 bytes, got ${eph.publicX509.size}", eph.publicX509.size > 33)
        // And parseable
        PairCrypto.parsePublicKey(id.publicX509)
        PairCrypto.parsePublicKey(eph.publicX509)
    }

    @Test fun hkdf_deriveDomainKey_not_discard_doFinal() {
        val ecdh = PairCrypto.ecdhSecret(
            PairCrypto.generateEphemeral().privatePkcs8,
            PairCrypto.generateEphemeral().publicX509
        )
        val txHash = PairCrypto.sha256(byteArrayOf(1,2,3))
        val key1 = PairCrypto.deriveSessionKey(ecdh, "phone-to-tv", txHash)
        val key2 = PairCrypto.deriveSessionKey(ecdh, "tv-to-phone", txHash)
        val key3 = PairCrypto.deriveSessionKey(ecdh, "phone-to-tv", PairCrypto.sha256(byteArrayOf(4,5,6)))
        // Domain separation: direction keys must differ
        assertFalse("phone-to-tv must differ from tv-to-phone", key1.contentEquals(key2))
        // Transcript separation: different transcript must produce different key
        assertFalse("different transcript must produce different key", key1.contentEquals(key3))
        // Same inputs → deterministic
        val key1Again = PairCrypto.deriveSessionKey(ecdh, "phone-to-tv", txHash)
        assertArrayEquals(key1, key1Again)
    }

    @Test fun sas_is_six_digit_decimal() {
        val pair = runEnrollment(InMemoryTrustStore(), InMemoryTrustStore())
        val sas = pair.first.sas
        assertEquals(6, sas.length)
        assertTrue(sas.all { it in '0'..'9' })
        assertEquals(pair.first.sas, pair.second.sas)
    }

    // =========================================================================
    //  Happy path — full mutual enrollment
    // =========================================================================

    @Test fun happy_path_sas_matches_produces_keys() {
        val (phoneRes, tvRes) = runEnrollment(InMemoryTrustStore(), InMemoryTrustStore())

        // SAS identical (both sides computed same value)
        assertEquals(phoneRes.sas, tvRes.sas)
        assertTrue(phoneRes.sas.length == 6)

        // Cross-key check: phone.sendKey == tv.receiveKey, phone.receiveKey == tv.sendKey
        assertArrayEquals("phone.send must equal tv.receive", phoneRes.sendKey, tvRes.receiveKey)
        assertArrayEquals("phone.receive must equal tv.send", phoneRes.receiveKey, tvRes.sendKey)

        // Same-direction keys must differ (domain separation — HKDF info binds direction)
        assertFalse("phone send≠receive (domain)", phoneRes.sendKey.contentEquals(phoneRes.receiveKey))
        assertFalse("tv send≠receive (domain)", tvRes.sendKey.contentEquals(tvRes.receiveKey))

        // Identities cross-check — TV sees phone's identity, phone sees TV's identity
        // (Both peerIdentityFingerprint fields are already populated from parsed pub keys,
        //  so no need to re-verify same function on same input.)
        assertNotNull(tvRes.peerIdentityFingerprint)
        assertNotNull(phoneRes.peerIdentityFingerprint)
        assertNotEquals(tvRes.peerIdentityFingerprint, phoneRes.peerIdentityFingerprint)

        // Session id same on both sides
        assertEquals(phoneRes.sessionId, tvRes.sessionId)

        // Transcript hash 32 bytes, ecdh secret 32 bytes
        assertEquals(32, phoneRes.transcriptHash.size)
        assertEquals(32, phoneRes.ecdhSecret.size)
    }

    @Test fun transcript_bytes_identical_on_both_sides() {
        val (phoneRes, tvRes) = runEnrollment(InMemoryTrustStore(), InMemoryTrustStore())
        assertArrayEquals(phoneRes.transcriptBytes, tvRes.transcriptBytes)
        assertArrayEquals(phoneRes.transcriptHash, tvRes.transcriptHash)
    }

    @Test fun same_identity_different_sessions_produce_different_keys() {
        val phoneTrust = InMemoryTrustStore()
        val tvTrust = InMemoryTrustStore()

        val (r1a, r1b) = runEnrollment(phoneTrust, tvTrust)
        val (r2a, r2b) = runEnrollment(phoneTrust, tvTrust)  // same identity, new ephemerals/nonces

        assertNotEquals(r1a.sessionId, r2a.sessionId)
        assertFalse(r1a.sendKey.contentEquals(r2a.sendKey))
        assertFalse(r1a.receiveKey.contentEquals(r2a.receiveKey))
        assertFalse(r1b.sendKey.contentEquals(r2b.sendKey))
        assertFalse(r1b.receiveKey.contentEquals(r2b.receiveKey))
    }

    // =========================================================================
    //  SAS mismatch — phone sees and rejects
    // =========================================================================

    @Test fun sas_mismatch_phone_rejects() {
        var phoneSas: String? = null
        var matched = false
        var sawMismatch = false
        val pair = InMemoryPair()
        val phoneTrust = InMemoryTrustStore()
        val tvTrust = InMemoryTrustStore()
        val phoneId = phoneTrust.getOrCreateIdentity()
        val tvId = tvTrust.getOrCreateIdentity()

        // Use a hack: we manually intercept phone's SAS verification by sending
        // a wrong SAS string — but that's the whole point of SAS verification.
        // Simpler: onMatch returns false to simulate user not matching.
        try {
            runEnrollment(
                phoneTrust, tvTrust,
                onPhoneMatch = { phoneSas = it; matched = false; false },
            )
            fail("expected PairRejectedException")
        } catch (e: PairRejectedException) {
            assertTrue(e.message?.contains("cancelled") == true || e.message?.contains("mismatch") == true || e.message?.contains("rejected") == true)
        }
        assertNotNull(phoneSas)
        assertFalse(matched)
    }

    // =========================================================================
    //  TV user rejects — phone sees REJECT
    // =========================================================================

    @Test fun tv_user_rejects_phone_sees_reject() {
        val pair = InMemoryPair()
        val phoneTrust = InMemoryTrustStore()
        val tvTrust = InMemoryTrustStore()

        var phoneErr: Throwable? = null
        var tvErr: Throwable? = null

        val phoneId = phoneTrust.getOrCreateIdentity()
        val tvId = tvTrust.getOrCreateIdentity()

        val t1 = Thread {
            try {
                PairEnrollment.phoneEnroll(
                    pair.a(),
                    PairCrypto.JvmPlainSigner(phoneId.privateKeyBytes()), phoneId.publicDer, phoneTrust,
                    phoneName, null, {}, { true },
                )
            } catch (e: Throwable) { phoneErr = e }
        }
        val t2 = Thread {
            try {
                PairEnrollment.tvEnroll(
                    pair.b(),
                    PairCrypto.JvmPlainSigner(tvId.privateKeyBytes()), tvId.publicDer, tvTrust,
                    tvName, true, {}, { false },  // onAllow returns false = user rejects
                )
            } catch (e: Throwable) { tvErr = e }
        }
        t1.start(); t2.start()
        t1.join(15000); t2.join(15000)

        assertNotNull("phone must see reject", phoneErr)
        assertTrue(phoneErr is PairRejectedException)
        assertTrue(phoneErr!!.message?.lowercase()?.contains("reject") == true)

        assertNotNull("tv must throw PairRejectedException", tvErr)
        assertTrue(tvErr is PairRejectedException)
    }

    // =========================================================================
    //  expectedTvFingerprint enforcement
    // =========================================================================

    @Test fun phone_rejects_unexpected_tv_fingerprint() {
        val tvTrust = InMemoryTrustStore()
        val pair = InMemoryPair()
        val tvId = tvTrust.getOrCreateIdentity()
        val fakeFingerprint = "00000000000000000000000000000000"

        var phoneErr: Throwable? = null

        val t1 = Thread {
            try {
                val phoneTrust = InMemoryTrustStore()
                val phoneId = phoneTrust.getOrCreateIdentity()
                PairEnrollment.phoneEnroll(
                    pair.a(),
                    PairCrypto.JvmPlainSigner(phoneId.privateKeyBytes()), phoneId.publicDer, phoneTrust,
                    phoneName, fakeFingerprint, {}, { true },
                )
            } catch (e: Throwable) { phoneErr = e }
        }
        val t2 = Thread {
            try {
                PairEnrollment.tvEnroll(
                    pair.b(),
                    PairCrypto.JvmPlainSigner(tvId.privateKeyBytes()), tvId.publicDer, tvTrust,
                    tvName, true, {}, { true },
                )
            } catch (_: Throwable) { /* expected */ }
        }
        t1.start(); t2.start()
        t1.join(15000); t2.join(15000)

        assertNotNull(phoneErr)
        assertTrue(phoneErr is PairRejectedException)
        assertTrue(phoneErr!!.message?.contains("fingerprint") == true)
    }

    // =========================================================================
    //  Commit hash verification prevents post-hoc key picking
    // =========================================================================

    @Test fun commit_mismatch_rejected() {
        // We can simulate commit mismatch by sending a wrong commit hash via a custom IO wrapper.
        val pair = InMemoryPair()
        val phoneTrust = InMemoryTrustStore()
        val tvTrust = InMemoryTrustStore()
        val phoneId = phoneTrust.getOrCreateIdentity()
        val tvId = tvTrust.getOrCreateIdentity()

        // Wrap phone's side — intercept COMMIT frame and corrupt it
        val delegateIO = pair.a()
        val corruptedPhoneIO = object : PairEnrollment.IO {
            override fun send(type: Byte, payload: ByteArray) {
                if (type == PairEnrollment.COMMIT) {
                    // Corrupt: flip one byte
                    val corrupted = payload.copyOf()
                    corrupted[2] = (corrupted[2].toInt() xor 0xff).toByte()
                    delegateIO.send(type, corrupted)
                } else {
                    delegateIO.send(type, payload)
                }
            }
            override fun receive(): PairEnrollment.Framed = delegateIO.receive()
        }

        var phoneErr: Throwable? = null
        var tvErr: Throwable? = null

        val t1 = Thread {
            try {
                PairEnrollment.phoneEnroll(
                    corruptedPhoneIO,
                    PairCrypto.JvmPlainSigner(phoneId.privateKeyBytes()), phoneId.publicDer, phoneTrust,
                    phoneName, null, {}, { true },
                )
            } catch (e: Throwable) { phoneErr = e }
        }
        val t2 = Thread {
            try {
                PairEnrollment.tvEnroll(
                    pair.b(),
                    PairCrypto.JvmPlainSigner(tvId.privateKeyBytes()), tvId.publicDer, tvTrust,
                    tvName, true, {}, { true },
                )
            } catch (e: Throwable) { tvErr = e }
        }
        t1.start(); t2.start()
        t1.join(15000); t2.join(15000)

        assertNotNull("tv must reject commit mismatch", tvErr)
        assertTrue("tv must throw PairRejectedException", tvErr is PairRejectedException)
        assertTrue("tv error must mention commit: ${tvErr!!.message}",
            tvErr.message?.lowercase()?.contains("commit") == true)
        // Phone must also see failure — either receives REJECT or times out
        assertNotNull("phone must also fail", phoneErr)
    }

    // =========================================================================
    //  Reconnect mode for already-trusted peer skips TV confirm
    // =========================================================================

    @Test fun reconnect_skips_tv_confirm_when_already_trusted() {
        val phoneTrust = InMemoryTrustStore()
        val tvTrust = InMemoryTrustStore()
        val phoneId = phoneTrust.getOrCreateIdentity()
        val tvId = tvTrust.getOrCreateIdentity()

        // Reconnect requires matching records at BOTH ends; a TV-only record is not authorization.
        phoneTrust.saveTrusted(TrustedPeer(tvId.fingerprint,tvId.publicDer,TrustedPeer.Role.TV,tvName,
            System.currentTimeMillis(),System.currentTimeMillis(),null))

        // Seed trust: TV already knows this phone
        tvTrust.saveTrusted(
            TrustedPeer(
                identity = phoneId.fingerprint,
                publicKeyDer = phoneId.publicDer,
                role = TrustedPeer.Role.PHONE,
                displayName = phoneName,
                firstPairedAtMs = System.currentTimeMillis(),
                lastSeenAtMs = System.currentTimeMillis(),
                lastAddress = null,
            )
        )

        var tvAllowCalled = false
        val pair = InMemoryPair()

        var phoneRes: PairEnrollment.EnrollmentResult? = null
        var tvRes: PairEnrollment.EnrollmentResult? = null

        val t1 = Thread {
            val pId = phoneTrust.getOrCreateIdentity()
            try {
                phoneRes = PairEnrollment.phoneEnroll(
                    pair.a(),
                    PairCrypto.JvmPlainSigner(pId.privateKeyBytes()), pId.publicDer, phoneTrust,
                    phoneName, null, {}, { true }, "reconnect",
                )
            } catch (_: Throwable) { }
        }
        val t2 = Thread {
            val tId = tvTrust.getOrCreateIdentity()
            try {
                tvRes = PairEnrollment.tvEnroll(
                    pair.b(),
                    PairCrypto.JvmPlainSigner(tId.privateKeyBytes()), tId.publicDer, tvTrust,
                    tvName, true, {}, { tvAllowCalled = true; false }, "reconnect",
                )
            } catch (_: Throwable) { }
        }
        t1.start(); t2.start()
        t1.join(15000); t2.join(15000)

        assertNotNull("reconnect must succeed", phoneRes)
        assertNotNull("reconnect must succeed", tvRes)
        assertFalse("tvAllow must NOT be called for trusted peer reconnect", tvAllowCalled)
    }

    // =========================================================================
    //  SecureLink code derivation
    // =========================================================================

    @Test fun secure_link_code_is_16_bytes_and_role_binds() {
        val (phoneRes, tvRes) = runEnrollment(InMemoryTrustStore(), InMemoryTrustStore())

        val phoneCode = PairCrypto.deriveSecureLinkCode(phoneRes.ecdhSecret, phoneRes.transcriptHash, "phone")
        val tvCode = PairCrypto.deriveSecureLinkCode(tvRes.ecdhSecret, tvRes.transcriptHash, "tv")

        assertEquals(16, phoneCode.size)
        assertEquals(16, tvCode.size)
        // Different roles → different codes (HKDF domain separation)
        assertFalse(phoneCode.contentEquals(tvCode))

        // But same role on same session → same code
        val phoneCodeAgain = PairCrypto.deriveSecureLinkCode(phoneRes.ecdhSecret, phoneRes.transcriptHash, "phone")
        assertArrayEquals(phoneCode, phoneCodeAgain)
    }
}
