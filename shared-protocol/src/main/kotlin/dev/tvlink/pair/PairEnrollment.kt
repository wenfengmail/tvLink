package dev.tvlink.pair

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/** R4 enrollment: phone commits version/mode/identity/ephemeral/nonce/name, TV reveals,
 * then phone reveals. Signed role-separated proofs authenticate the transcript before
 * signed bilateral user approvals (or pinned reconnect). SAS is computed locally.
 * IO must provide a total handshake deadline; PairSocket closes at 60 seconds. */
object PairEnrollment {

    const val COMMIT: Byte = 1
    const val HELLO: Byte = 2
    const val SAS_FRAME: Byte = 3
    const val ACCEPT: Byte = 4
    const val READY: Byte = 5
    const val REJECT: Byte = 6

    /** IO contract: framed u8 type + u32 length + payload. */
    interface IO {
        fun send(type: Byte, payload: ByteArray)
        fun receive(): Framed
    }

    data class Framed(val type: Byte, val payload: ByteArray) {
        override fun equals(other: Any?) = other is Framed && type == other.type && payload.contentEquals(other.payload)
        override fun hashCode() = type.toInt()
    }

    data class EnrollmentResult(
        val sendKey: ByteArray,        // 16-byte AES key for our direction
        val receiveKey: ByteArray,     // 16-byte AES key for peer→us direction
        val sessionId: String,         // canonical session identifier
        val peerIdentityFingerprint: String,
        val peerIdentityPub: ByteArray,
        val peerName: String,
        val sas: String,
        val transcriptBytes: ByteArray,
        val transcriptHash: ByteArray, // sha256 of transcriptBytes (32 bytes)
        val ecdhSecret: ByteArray,
        val mode: String,              // "enroll" or "reconnect"
    ) {
        override fun equals(other: Any?) = other is EnrollmentResult &&
            sendKey.contentEquals(other.sendKey) &&
            receiveKey.contentEquals(other.receiveKey) &&
            sessionId == other.sessionId &&
            peerIdentityFingerprint == other.peerIdentityFingerprint &&
            sas == other.sas &&
            transcriptBytes.contentEquals(other.transcriptBytes) &&
            ecdhSecret.contentEquals(other.ecdhSecret)
        override fun hashCode() = sessionId.hashCode()
        override fun toString() = "EnrollmentResult(mode=$mode)"
    }

    // =========================================================================
    //  Encoding helpers — bounded length-prefixed read/write
    // =========================================================================

    private fun DataOutputStream.boundedWrite(data: ByteArray, max: Int) {
        require(data.size in 0..max) { "Field ${data.size}B exceeds max $max" }
        writeInt(data.size)
        write(data)
    }

    private fun DataInputStream.boundedRead(max: Int, name: String): ByteArray {
        val size = readInt()
        if (size < 0 || size > max) throw IOException("$name size invalid: $size (max $max)")
        val out = ByteArray(size)
        readFully(out)
        return out
    }

    private data class Hello(val mode: String, val id: ByteArray, val eph: ByteArray, val nonce: ByteArray, val name: ByteArray)
    private fun hello(mode: String, role: Int, id: ByteArray, eph: ByteArray, nonce: ByteArray, name: String): ByteArray =
        ByteArrayOutputStream().also { out -> DataOutputStream(out).apply {
            require(mode == "enroll" || mode == "reconnect")
            writeByte(4); writeByte(role); writeByte(if (mode == "reconnect") 1 else 0)
            boundedWrite(id, PairCrypto.MAX_PUB_DER); boundedWrite(eph, PairCrypto.MAX_PUB_DER)
            require(nonce.size == 32); write(nonce); boundedWrite(name.toByteArray(Charsets.UTF_8), PairCrypto.MAX_NAME)
        } }.toByteArray()
    private fun parse(payload: ByteArray, role: Int): Hello {
        val input = DataInputStream(payload.inputStream())
        require(input.readUnsignedByte() == 4 && input.readUnsignedByte() == role) { "invalid_role_version" }
        val mode = when(input.readUnsignedByte()) { 0 -> "enroll"; 1 -> "reconnect"; else -> throw PairRejectedException("invalid_mode") }
        val id = input.boundedRead(PairCrypto.MAX_PUB_DER, "identity")
        val eph = input.boundedRead(PairCrypto.MAX_PUB_DER, "ephemeral")
        PairCrypto.parsePublicKey(id); PairCrypto.parsePublicKey(eph)
        val nonce = ByteArray(32).also(input::readFully)
        require(nonce.any { it != 0.toByte() }) { "invalid_nonce" }
        val name = input.boundedRead(PairCrypto.MAX_NAME, "name")
        require(input.available() == 0 && name.isNotEmpty()) { "invalid_trailing_name" }
        val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
        decoder.decode(java.nio.ByteBuffer.wrap(name))
        return Hello(mode,id,eph,nonce,name)
    }
    private fun frame(io: IO, type: Byte): ByteArray {
        val f = io.receive()
        if (f.type == REJECT) throw PairRejectedException("peer_rejected")
        if (f.type != type) throw PairRejectedException("invalid_frame")
        return f.payload
    }
    private fun pinned(store: TrustStore, h: Hello, role: TrustedPeer.Role): Boolean {
        val peer = store.findTrusted(PairCrypto.identityFingerprint(h.id)) ?: return false
        return peer.role == role && PairCrypto.constantTimeEquals(peer.publicKeyDer,h.id)
    }
    private fun transcript(phone: ByteArray, tv: ByteArray, commit: ByteArray): ByteArray =
        "tvlink-pair-r4".toByteArray(Charsets.US_ASCII) + commit + phone + tv
    private fun result(phone: Boolean, peer: Hello, bytes: ByteArray, secret: ByteArray, sig: ByteArray, tvSig: ByteArray): EnrollmentResult {
        val hash = PairCrypto.sha256(bytes)
        val sid = dev.tvlink.protocol.SecureLink.formatCode(PairCrypto.sha256(bytes + sig + tvSig).copyOf(16))
        return EnrollmentResult(PairCrypto.deriveSessionKey(secret,if(phone) "phone-to-tv" else "tv-to-phone",hash),
            PairCrypto.deriveSessionKey(secret,if(phone) "tv-to-phone" else "phone-to-tv",hash),sid,
            PairCrypto.identityFingerprint(peer.id),peer.id,peer.name.toString(Charsets.UTF_8),PairCrypto.computeSas(bytes,secret),bytes,hash,secret,peer.mode)
    }
    private inline fun guarded(io: IO, block: () -> EnrollmentResult): EnrollmentResult = try { block() } catch(e: Exception) {
        runCatching { io.send(REJECT, "pair_rejected".toByteArray(Charsets.US_ASCII)) }
        if(e is PairRejectedException) throw e
        throw PairRejectedException("invalid_handshake")
    }
    private fun confirmation(io: IO, signer: PairCrypto.Signer, peer: Hello, phone: Boolean,
        bytes: ByteArray, final: ByteArray, allow: () -> Boolean) {
        val executor=java.util.concurrent.Executors.newSingleThreadExecutor()
        val peerVerified=java.util.concurrent.CountDownLatch(1)
        val local=executor.submit<Boolean> {
            if(!allow()) { io.send(REJECT,"user_rejected".toByteArray(Charsets.US_ASCII)); false }
            else {
                io.send(ACCEPT,signer.sign(bytes+final+byteArrayOf(if(phone) 3 else 4)))
                check(peerVerified.await(55,java.util.concurrent.TimeUnit.SECONDS)) { "approval_timeout" }
                io.send(ACCEPT,signer.sign(bytes+final+byteArrayOf(if(phone) 5 else 6)))
                true
            }
        }
        try {
            val approval=frame(io,ACCEPT)
            if(!PairCrypto.verifySignature(PairCrypto.parsePublicKey(peer.id),bytes+final+byteArrayOf(if(phone) 4 else 3),approval))
                throw PairRejectedException("approval_rejected")
            peerVerified.countDown()
            // Keep a socket reader alive while our local prompt is pending; cancellation/EOF
            // must wake the other side even if one side already approved.
            val receipt=frame(io,ACCEPT)
            if(!PairCrypto.verifySignature(PairCrypto.parsePublicKey(peer.id),bytes+final+byteArrayOf(if(phone) 6 else 5),receipt))
                throw PairRejectedException("approval_rejected")
            if(!local.get(55,java.util.concurrent.TimeUnit.SECONDS)) throw PairRejectedException("user_rejected")
        } finally { local.cancel(true);executor.shutdownNow() }
    }
    fun phoneEnroll(io: IO, signer: PairCrypto.Signer, identityPub: ByteArray, trustStore: TrustStore,
        phoneName: String, expectedTvFingerprint: String?, onSas: (String)->Unit, onMatch: (String)->Boolean,
        mode: String = "enroll"): EnrollmentResult = guarded(io) {
        val eph=PairCrypto.generateEphemeral()
        val reveal=hello(mode,0,identityPub,eph.publicX509,PairCrypto.newSessionNonce(),phoneName)
        val commit=PairCrypto.sha256(reveal)
        io.send(COMMIT,byteArrayOf(4, if(mode == "reconnect") 1 else 0)+commit)
        val tvBytes=frame(io,SAS_FRAME); val tv=parse(tvBytes,1)
        if(expectedTvFingerprint != null && expectedTvFingerprint != PairCrypto.identityFingerprint(tv.id)) throw PairRejectedException("fingerprint_rejected")
        require(tv.mode == mode) { "mode_mismatch" }
        if(mode == "reconnect" && !pinned(trustStore,tv,TrustedPeer.Role.TV)) throw PairRejectedException("pin_rejected")
        io.send(HELLO,reveal)
        val bytes=transcript(reveal,tvBytes,commit); val secret=PairCrypto.ecdhSecret(eph.privatePkcs8,tv.eph)
        val sas=PairCrypto.computeSas(bytes,secret)
        // TV signs before phone can skip confirmation: reconnect is authenticated at both ends.
        val proof=frame(io,READY)
        if(!PairCrypto.verifySignature(PairCrypto.parsePublicKey(tv.id),bytes+byteArrayOf(1),proof)) throw PairRejectedException("signature_rejected")
        if(mode == "enroll") onSas(sas)
        val sig=signer.sign(bytes+byteArrayOf(0)); io.send(ACCEPT,sig)
        val final=frame(io,READY)
        if(!PairCrypto.verifySignature(PairCrypto.parsePublicKey(tv.id),bytes+sig+byteArrayOf(2),final)) throw PairRejectedException("signature_rejected")
        confirmation(io,signer,tv,true,bytes,final) { mode == "reconnect" || onMatch(sas) }
        result(true,tv,bytes,secret,sig,final)
    }
    fun tvEnroll(io: IO, signer: PairCrypto.Signer, identityPub: ByteArray, trustStore: TrustStore,
        tvName: String, allowAutoAcceptForTrusted: Boolean=true, onSas: (String)->Unit, onAllow: (String)->Boolean,
        mode: String?=null, onPeer: (String)->Unit = {}): EnrollmentResult = guarded(io) {
        val initial=frame(io,COMMIT)
        require(initial.size == 34 && initial[0] == 4.toByte()) { "commit_rejected" }
        val proposed=when(initial[1].toInt()) {0->"enroll";1->"reconnect";else->throw PairRejectedException("mode_rejected")}
        if(mode != null && mode != proposed) throw PairRejectedException("mode_rejected")
        val commit=initial.copyOfRange(2,34)
        val eph=PairCrypto.generateEphemeral()
        val tvBytes=hello(proposed,1,identityPub,eph.publicX509,PairCrypto.newSessionNonce(),tvName)
        io.send(SAS_FRAME,tvBytes)
        val reveal=frame(io,HELLO)
        if(!PairCrypto.constantTimeEquals(commit,PairCrypto.sha256(reveal))) throw PairRejectedException("commit_rejected")
        val phone=parse(reveal,0); require(phone.mode == proposed) { "mode_rejected" }
        if(proposed == "reconnect" && !pinned(trustStore,phone,TrustedPeer.Role.PHONE)) throw PairRejectedException("pin_rejected")
        onPeer(phone.name.toString(Charsets.UTF_8))
        val bytes=transcript(reveal,tvBytes,commit); val secret=PairCrypto.ecdhSecret(eph.privatePkcs8,phone.eph)
        val sas=PairCrypto.computeSas(bytes,secret)
        val auto=proposed == "reconnect" && allowAutoAcceptForTrusted
        io.send(READY,signer.sign(bytes+byteArrayOf(1)))
        val sig=frame(io,ACCEPT)
        if(!PairCrypto.verifySignature(PairCrypto.parsePublicKey(phone.id),bytes+byteArrayOf(0),sig)) throw PairRejectedException("signature_rejected")
        if(!auto) onSas(sas)
        val final=signer.sign(bytes+sig+byteArrayOf(2));io.send(READY,final)
        confirmation(io,signer,phone,false,bytes,final) { auto || onAllow(sas) }
        result(false,phone,bytes,secret,sig,final)
    }
}
class PairRejectedException(code: String) : IOException(code)
