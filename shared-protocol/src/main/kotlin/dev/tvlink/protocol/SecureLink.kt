package dev.tvlink.protocol

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** One explicitly paired connection. A fresh one-time 128-bit TV code is entered on the phone. */
class SecureLink private constructor(
    private val socket: Socket,
    private val input: DataInputStream,
    private val output: DataOutputStream,
    sendKey: ByteArray,
    receiveKey: ByteArray,
    val sessionId: String,
    private val writer: SocketWriteDeadline,
    private val onWrite: (WriteMetric) -> Unit,
) : Closeable {
    enum class Type {
        PING, WALL, LAUNCH, START, CONFIG, FRAME, INPUT, RETURN, ERROR, FIRST_FRAME,
        DIAGNOSTIC_OFFER, DIAGNOSTIC_BEGIN, DIAGNOSTIC, DIAGNOSTIC_ACK,
        WIRED_BYTES_HELLO, WIRED_BYTES_OFFER, WIRED_BYTES_READY,
        WIRED_BYTES_BEGIN, WIRED_BYTES_DATA, WIRED_BYTES_END, WIRED_BYTES_ACK,
        VIDEO_OFFER, VIDEO_BIND, TARGET_EXITING, VIDEO_RESYNC,
        MEDIA_REBIND_REQUEST, MEDIA_REBIND_OFFER, MEDIA_REBIND_READY, MEDIA_FIRST_FRAME,
        MEDIA_INPUT, MEDIA_RESYNC, END, END_ACK, MEDIA_REBIND_BOUND,
        SESSION_END, SESSION_END_ACK,
        AUDIO_REQUEST, AUDIO_OFFER, AUDIO_BIND, AUDIO_PCM, AUDIO_STATUS,
        AUDIO_UDP_REQUEST, AUDIO_UDP_OFFER, AUDIO_UDP_READY,
        AAC_HELLO, AAC_CONFIG, AAC_AU, AAC_REQUEST, AAC_OFFER,
    }
    data class Message(val type: Type, val request: Long, val bytes: ByteArray)
    data class WriteMetric(
        val type: Type?, val request: Long, val waitNs: Long, val elapsedNs: Long, val outcome: String,
        val frame: Long = 0, val bytes: Int = 0, val packNs: Long = -1, val encryptNs: Long = -1,
        val writeNs: Long = -1, val flushNs: Long = -1, val ioStartNs: Long = -1,
    ) {
        override fun toString() = "write type=${type ?: "handshake"} request=$request waitNs=$waitNs elapsedNs=$elapsedNs outcome=$outcome " +
            "frame=$frame bytes=$bytes packNs=$packNs encryptNs=$encryptNs writeNs=$writeNs flushNs=$flushNs"
    }

    // Owned by the single reader. Available bytes include the buffered stream and
    // are an estimate, not a kernel Recv-Q or a count of complete frames.
    class ReadTiming {
        var startNs = 0L
        var availableBytes = -1
        var readNs = -1L
        var decryptNs = -1L
        var recordBytes = -1
        var copyNs = -1L
    }

    val diagnosticSocket: Socket get() = socket

    val sessionTag = sessionId.take(16) // Historical numeric telemetry format; not a session capability.
    private val send = RecordCipher(sendKey)
    private val receive = RecordCipher(receiveKey)
    // New AAC records are forbidden on ordinary control/video/PCM links. Only the
    // AAC factory calls this after original AudioOffer authentication and binding.
    private var aacAudioChild = false
    internal fun allowAacOnAuthenticatedAudioChild() { aacAudioChild = true }
    private fun requireAacChannel(type: Type) {
        if (type == Type.AAC_HELLO || type == Type.AAC_CONFIG || type == Type.AAC_AU) {
            check(aacAudioChild) { "AAC rejected outside authenticated audio child" }
        }
    }

    fun isDiagnosticPair(phone: Boolean): Boolean {
        val local = if (phone) DiagnosticLoad.PHONE_IP else DiagnosticLoad.TV_IP
        val peer = if (phone) DiagnosticLoad.TV_IP else DiagnosticLoad.PHONE_IP
        return socket.localAddress.hostAddress == local && socket.inetAddress.hostAddress == peer &&
            (if (phone) socket.port else socket.localPort) == PORT
    }

    fun write(type: Type, request: Long = 0, bytes: ByteArray = ByteArray(0), frame: Long = 0,
              observe: ((WriteMetric) -> Unit)? = null) {
        require(request >= 0 && bytes.size <= MAX_PAYLOAD)
        requireAacChannel(type)
        var packNs = -1L
        var encryptNs = -1L
        var writeNs = -1L
        var flushNs = -1L
        var ioStartNs = -1L
        writer.write({ wait, ns, outcome ->
            val sample = outcome != "ok" || ns >= 25_000_000 || frame == 1L || frame > 0 && frame % 60 == 0L
            if (sample || observe != null) {
                val metric = WriteMetric(type, request, wait, ns, outcome, frame, bytes.size, packNs, encryptNs, writeNs, flushNs, ioStartNs)
                if (sample) runCatching { onWrite(metric) }
                observe?.let { runCatching { it(metric) } }
            }
        }) {
            var start = System.nanoTime()
            val clear = ByteBuffer.allocate(9 + bytes.size).put(type.ordinal.toByte()).putLong(request).put(bytes).array()
            packNs = System.nanoTime() - start
            start = System.nanoTime()
            val encrypted = try { send.encrypt(clear) } finally {
                if (type == Type.AUDIO_UDP_OFFER) clear.fill(0)
                encryptNs = System.nanoTime() - start
            }
            start = System.nanoTime()
            ioStartNs = start
            try {
                output.writeInt(encrypted.size)
                output.write(encrypted)
            } finally { writeNs = System.nanoTime() - start }
            start = System.nanoTime()
            try { output.flush() } finally { flushNs = System.nanoTime() - start }
        }
    }

    fun read(timing: ReadTiming? = null): Message {
        if (timing != null) {
            timing.startNs = System.nanoTime()
            timing.availableBytes = -1
            timing.readNs = -1
            timing.decryptNs = -1
            timing.recordBytes = -1
            timing.copyNs = -1
        }
        val encrypted = try {
            if (timing != null) timing.availableBytes = input.available()
            val length = input.readInt()
            if (length !in 25..MAX_PAYLOAD + 25) throw IOException("Invalid record size")
            timing?.recordBytes = length
            ByteArray(length).also(input::readFully)
        } finally {
            if (timing != null) timing.readNs = System.nanoTime() - timing.startNs
        }
        val decryptStart = if (timing != null) System.nanoTime() else 0L
        val clear = try { ByteBuffer.wrap(receive.decrypt(encrypted)) } finally {
            if (timing != null) timing.decryptNs = System.nanoTime() - decryptStart
        }
        val type = Type.entries.getOrNull(clear.get().toInt()) ?: throw IOException("Invalid record type")
        requireAacChannel(type)
        val request = clear.long
        if (request < 0) throw IOException("Invalid request")
        val copyStart = if (timing != null) System.nanoTime() else 0L
        val bytes = try { ByteArray(clear.remaining()).also { clear.get(it) } }
            finally { if (type == Type.AUDIO_UDP_OFFER) clear.array().fill(0) }
        if (timing != null) timing.copyNs = System.nanoTime() - copyStart
        return Message(type, request, bytes)
    }

    override fun close() = socket.close()

    companion object {
        const val PORT = 47259
        const val MAX_PAYLOAD = 2 * 1024 * 1024
        private const val ID = 0x54564c32
        private val random = SecureRandom()

        fun newCode(): ByteArray = ByteArray(16).also(random::nextBytes)
        fun formatCode(code: ByteArray): String = code.joinToString("") { "%02X".format(it.toInt() and 255) }
        fun parseCode(text: String): ByteArray {
            val normalized = text.replace(" ", "").replace("-", "")
            require(normalized.matches(Regex("[0-9a-fA-F]{32}"))) { "需要 32 位十六进制配对码" }
            return ByteArray(16) { normalized.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }

        private fun report(observer: (WriteMetric) -> Unit, type: Type?, request: Long, wait: Long, ns: Long, outcome: String) {
            if (outcome != "ok" || ns >= 25_000_000) runCatching { observer(WriteMetric(type, request, wait, ns, outcome)) }
        }

        /** Build a SecureLink from a socket whose encryption keys were already negotiated
         *  out-of-band (e.g. via PairEnrollment handshake). Skips the 32-bit-code handshake. */
        fun wrapWithKeys(
            socket: Socket, sendKey: ByteArray, receiveKey: ByteArray, sessionId: String,
            onWrite: (WriteMetric) -> Unit = {},
        ): SecureLink {
            require(sendKey.size == 16 && receiveKey.size == 16) { "AES-128 keys required" }
            require(sessionId.matches(Regex("[0-9A-F]{32}"))) { "invalid_session" }
            require(!MessageDigest.isEqual(sendKey,receiveKey)) { "invalid_direction_keys" }
            try {
                socket.tcpNoDelay = true
                socket.soTimeout = 5_000
                val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
                val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
                val writer = SocketWriteDeadline(socket)
                return SecureLink(socket, input, output, sendKey, receiveKey, sessionId, writer, onWrite)
            } catch (e: Exception) {
                runCatching { socket.close() }
                throw e
            }
        }

        fun authenticate(socket: Socket, code: ByteArray, phone: Boolean, onWrite: (WriteMetric) -> Unit = {}): SecureLink {
            require(code.size == 16)
            try {
                socket.tcpNoDelay = true
                socket.soTimeout = 8_000
                val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
                val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
                val local = ByteArray(32).also(random::nextBytes)
                val remote = ByteArray(32)
                val writer = SocketWriteDeadline(socket)
                fun writeHandshake(action: () -> Unit) = writer.write({ wait, ns, outcome ->
                    report(onWrite, null, 0, wait, ns, outcome)
                }, action)
                fun writeHello() = writeHandshake { output.writeInt(ID); output.write(local); output.flush() }
                fun readHello() {
                    if (input.readInt() != ID) throw IOException("Invalid pairing protocol")
                    input.readFully(remote)
                }
                if (phone) { writeHello(); readHello() } else { readHello(); writeHello() }
                val transcript = if (phone) local + remote else remote + local
                val master = mac(code, "tvlink-probe-2", transcript)
                fun writeProof(role: String) = writeHandshake { output.write(mac(master, role, transcript)); output.flush() }
                fun checkProof(role: String) {
                    val proof = ByteArray(32).also(input::readFully)
                    if (!MessageDigest.isEqual(mac(master, role, transcript), proof)) throw IOException("Pairing authentication failed")
                }
                if (phone) { checkProof("tv proof"); writeProof("phone proof") }
                else { writeProof("tv proof"); checkProof("phone proof") }
                val pv = mac(master, "phone to tv", transcript).copyOf(16)
                val vp = mac(master, "tv to phone", transcript).copyOf(16)
                val session = formatCode(MessageDigest.getInstance("SHA-256").digest(transcript).copyOf(16))
                master.fill(0)
                socket.soTimeout = 5_000
                return SecureLink(socket, input, output, if (phone) pv else vp, if (phone) vp else pv, session, writer, onWrite)
            } catch (e: Exception) {
                runCatching { socket.close() }
                throw e
            }
        }

        private fun mac(key: ByteArray, domain: String, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            update(domain.toByteArray(Charsets.US_ASCII))
            update(0.toByte())
            doFinal(data)
        }
    }
}

internal class RecordCipher(key: ByteArray) {
    private val secret = SecretKeySpec(key, "AES")
    private var sequence = 0L

    fun encrypt(data: ByteArray): ByteArray = transform(Cipher.ENCRYPT_MODE, data)
    fun decrypt(data: ByteArray): ByteArray = transform(Cipher.DECRYPT_MODE, data)

    private fun transform(mode: Int, data: ByteArray): ByteArray {
        check(sequence >= 0 && sequence < Long.MAX_VALUE)
        val iv = ByteBuffer.allocate(12).putInt(0).putLong(sequence).array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(mode, secret, GCMParameterSpec(128, iv))
        return cipher.doFinal(data).also { sequence++ }
    }
}
