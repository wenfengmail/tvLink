package dev.tvlink.pair

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** Storage boundary only. Android supplies its own JSON parser and Keystore decryptor. */
object TrustRecordReader {
    const val MAX_PEERS = 128

    // No nested cause: JSON and provider exceptions can contain record material.
    class RecordException(val category: String) : IllegalStateException(category)

    fun read(decrypt: () -> ByteArray, parse: (String) -> List<TrustedPeer>): List<TrustedPeer> {
        val bytes = try {
            decrypt()
        } catch (e: Exception) {
            throw RecordException(if (e is IllegalStateException && e.message == "trust_key_missing")
                "trust_key_missing" else "trust_cipher_invalid")
        }
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) {
            throw RecordException("trust_utf8_invalid")
        }
        val peers = try {
            parse(text)
        } catch (e: RecordException) {
            throw e
        } catch (_: Exception) {
            throw RecordException("trust_parse_invalid")
        }
        if (peers.size > MAX_PEERS) throw RecordException("trust_limit")
        val identities = HashSet<String>()
        peers.forEach {
            validatePeer(it)
            if (!identities.add(it.identity)) throw RecordException("trust_duplicate_identity")
        }
        return peers
    }

    fun parseRole(value: String): TrustedPeer.Role = try {
        TrustedPeer.Role.valueOf(value)
    } catch (_: Exception) {
        throw RecordException("trust_role_invalid")
    }

    fun validatePeer(peer: TrustedPeer) {
        try {
            PairCrypto.parsePublicKey(peer.publicKeyDer)
        } catch (_: Exception) {
            throw RecordException("trust_public_invalid")
        }
        if (peer.identity != PairCrypto.identityFingerprint(peer.publicKeyDer))
            throw RecordException("trust_pin_invalid")
    }
}
