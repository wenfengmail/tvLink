package dev.tvlink.pair

import org.junit.Assert.*
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** JVM boundary tests; injected parser failures do not certify Android org.json. */
class TrustRecordReaderTest {
    private fun peer(role: TrustedPeer.Role = TrustedPeer.Role.TV): TrustedPeer {
        val key = PairCrypto.generateIdentity()
        return TrustedPeer(key.fingerprint, key.publicX509, role, "电视 中文", 10, 20, null)
    }

    private fun rejects(category: String, action: () -> Unit) {
        try {
            action()
            fail("Expected storage rejection")
        } catch (e: TrustRecordReader.RecordException) {
            assertEquals(category, e.category)
            assertEquals(category, e.message)
            assertNull(e.cause)
        }
    }

    @Test fun decodedStringPreservesTwoPeersAndChinese() {
        val peers = listOf(peer(), peer(TrustedPeer.Role.PHONE))
        val text = "[{\"name\":\"电视 中文\"},{\"name\":\"手机\"}]"
        var calls = 0
        val result = TrustRecordReader.read({ text.toByteArray(Charsets.UTF_8) }) { decoded: String ->
            // Assert exact String at the real parser boundary, never an array of byte values.
            assertEquals(text, decoded)
            calls++
            peers
        }
        assertEquals(1, calls)
        assertEquals(2, result.size)
        assertArrayEquals(peers[0].publicKeyDer, result[0].publicKeyDer)
        assertArrayEquals(peers[1].publicKeyDer, result[1].publicKeyDer)
        assertEquals(TrustedPeer.Role.PHONE, result[1].role)
        assertEquals("电视 中文", result[0].displayName)
    }

    @Test fun emptyArrayIsDecodedAsString() {
        assertTrue(TrustRecordReader.read({ "[]".toByteArray() }) {
            assertEquals("[]", it)
            emptyList()
        }.isEmpty())
    }

    @Test fun malformedUtf8NeverReachesParser() {
        val invalid = listOf(byteArrayOf(0xc3.toByte(), 0x28), byteArrayOf(0xe4.toByte(), 0xb8.toByte()),
            byteArrayOf(0xc0.toByte(), 0xaf.toByte()), byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte()))
        invalid.forEach { bytes -> rejects("trust_utf8_invalid") {
            TrustRecordReader.read({ bytes }) { fail("Parser must not run"); emptyList() }
        } }
    }

    @Test fun malformedJsonParserFailureIsClosedAndSanitized() {
        rejects("trust_parse_invalid") {
            TrustRecordReader.read({ "[{broken private record".toByteArray() }) {
                throw IllegalArgumentException("parser diagnostic containing raw JSON")
            }
        }
    }

    @Test fun nonObjectParserFailureCannotReturnPartialTrust() {
        var observedFirstPeer = false
        rejects("trust_parse_invalid") {
            TrustRecordReader.read({ "[{},7]".toByteArray() }) {
                observedFirstPeer = true
                // Fault injection for Android getJSONObject(1), after element 0 was read.
                throw ClassCastException("non-object element")
            }
        }
        assertTrue(observedFirstPeer)
    }

    @Test fun duplicateIdentityRejectedEvenWithDifferentName() {
        val p = peer()
        rejects("trust_duplicate_identity") {
            TrustRecordReader.read({ "[]".toByteArray() }) { listOf(p, p.copy(displayName = "other")) }
        }
    }

    @Test fun malformedPublicKeyRejected() {
        val p = peer().copy(publicKeyDer = byteArrayOf(1, 2, 3))
        rejects("trust_public_invalid") { TrustRecordReader.read({ "[]".toByteArray() }) { listOf(p) } }
    }

    @Test fun publicPinMismatchRejected() {
        val p = peer().copy(identity = "0".repeat(32))
        rejects("trust_pin_invalid") { TrustRecordReader.read({ "[]".toByteArray() }) { listOf(p) } }
    }

    @Test fun invalidRoleRejectedAndValidRolesPreserved() {
        assertEquals(TrustedPeer.Role.TV, TrustRecordReader.parseRole("TV"))
        assertEquals(TrustedPeer.Role.PHONE, TrustRecordReader.parseRole("PHONE"))
        listOf("tv", "ADMIN", "", "PHONE ").forEach { role ->
            rejects("trust_role_invalid") { TrustRecordReader.parseRole(role) }
        }
    }

    @Test fun trustLimitRejected() {
        val p = peer()
        rejects("trust_limit") {
            TrustRecordReader.read({ "[]".toByteArray() }) { List(129) { p } }
        }
    }

    @Test fun missingKeyHasSeparateCategoryAndNeverParses() {
        rejects("trust_key_missing") {
            TrustRecordReader.read({ throw IllegalStateException("trust_key_missing") }) {
                fail("Parser must not run"); emptyList()
            }
        }
    }

    private fun encrypt(key: SecretKeySpec): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, ByteArray(12) { 3 }))
        doFinal("[]".toByteArray())
    }

    private fun readCipher(key: SecretKeySpec, encrypted: ByteArray) = TrustRecordReader.read({
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, ByteArray(12) { 3 }))
            doFinal(encrypted)
        }
    }) { fail("Unauthenticated plaintext must not reach parser"); emptyList() }

    @Test fun authenticatedCiphertextReachesStringParser() {
        val key = SecretKeySpec(ByteArray(32) { 1 }, "AES")
        val encrypted = encrypt(key)
        assertTrue(TrustRecordReader.read({
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, ByteArray(12) { 3 }))
                doFinal(encrypted)
            }
        }) { text: String -> assertEquals("[]", text); emptyList() }.isEmpty())
    }

    @Test fun wrongAesKeyFailsClosed() {
        val original = SecretKeySpec(ByteArray(32) { 1 }, "AES")
        rejects("trust_cipher_invalid") { readCipher(SecretKeySpec(ByteArray(32) { 2 }, "AES"), encrypt(original)) }
    }

    @Test fun tamperedCiphertextAndTagFailClosed() {
        val key = SecretKeySpec(ByteArray(32) { 1 }, "AES")
        val encrypted = encrypt(key)
        listOf(0, encrypted.lastIndex).forEach { index ->
            val tampered = encrypted.copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }
            rejects("trust_cipher_invalid") { readCipher(key, tampered) }
        }
    }

    @Test fun cipherProviderFailureSanitized() {
        rejects("trust_cipher_invalid") {
            TrustRecordReader.read({ throw IllegalArgumentException("cipher bytes and key diagnostic") }) {
                fail("Parser must not run"); emptyList()
            }
        }
    }
}
