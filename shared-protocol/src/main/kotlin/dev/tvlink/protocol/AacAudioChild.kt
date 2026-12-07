package dev.tvlink.protocol

import java.io.Closeable
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

/** Construction requires original one-time AudioOffer proof. No public wrapping of control/video links. */
class AacAudioChild private constructor(
    private val peer: SecureLink, private val binding: MediaBinding, private val sender: Boolean,
    private val current: () -> Boolean,
) : Closeable {
    private val gate = AacReceiveGate(binding, current)
    private var sentConfig = false
    @Volatile private var closed = false
    private var sentSeq = -1L
    private var sentSample = -1L
    private var sentReceipt = -1L
    /** Numeric endpoints of this proven child; never exposes peer keys, capability or a wrapping factory. */
    fun routeNumbers(): LongArray {
        checkCurrent()
        val socket = peer.diagnosticSocket
        fun address(bytes: ByteArray): Long = if (bytes.size == 4) java.nio.ByteBuffer.wrap(bytes).int.toLong() and 0xffffffffL else -1
        return longArrayOf(address(socket.localAddress.address), socket.localPort.toLong(),
            address(socket.inetAddress.address), socket.port.toLong(), socket.localAddress.address.size.toLong())
    }
    private fun checkCurrent() {
        if (!current()) close()
        check(!closed) { "aac_stale" }
    }
    fun sendConfig() {
        checkCurrent()
        check(sender && !closed && current() && !sentConfig)
        peer.write(SecureLink.Type.AAC_CONFIG, binding.request, AacFormat.config(binding)); sentConfig = true
    }
    fun sendActualConfig(csd: ByteArray) {
        checkCurrent()
        check(sender && !sentConfig)
        peer.write(SecureLink.Type.AAC_CONFIG, binding.request, AacFormat.verifiedConfig(binding, csd))
        sentConfig = true
    }
    fun send(au: AacFormat.Au) {
        checkCurrent()
        check(sender && !closed && current() && sentConfig)
        require(au.sequence > sentSeq && au.sampleIndex > sentSample && au.sourceReceiptNs >= sentReceipt)
        peer.write(SecureLink.Type.AAC_AU, binding.request, AacFormat.encode(binding, au))
        sentSeq = au.sequence; sentSample = au.sampleIndex; sentReceipt = au.sourceReceiptNs
    }
    fun receive(): AacFormat.Au? {
        checkCurrent()
        check(!sender && !closed && current())
        return try { gate.accept(peer.read()) } catch (e: Exception) { close(); throw e }
    }
    override fun close() { closed = true; gate.close(); peer.close() }
    companion object {
        private fun negotiate(peer: SecureLink, binding: MediaBinding, local: AacOptIn, current: () -> Boolean) {
            check(current())
            peer.allowAacOnAuthenticatedAudioChild()
            peer.write(SecureLink.Type.AAC_HELLO, binding.request, local.hello(binding))
            val hello = peer.read()
            require(hello.type == SecureLink.Type.AAC_HELLO && hello.request == binding.request)
            check(AacOptIn.agreed(local, AacOptIn.parse(hello.bytes, binding), current())) { "aac_declined" }
        }
        fun connect(offer: AudioOffer, address: InetAddress, local: AacOptIn, current: () -> Boolean, budgetMs: Long = 5000, socket: Socket = Socket()): AacAudioChild {
            require(budgetMs in 1..5000)
            check(current())
            val alarm = AudioListener.alarms.schedule({ socket.close() }, budgetMs, TimeUnit.MILLISECONDS)
            try {
                val peer = offer.connect(socket, address, budgetMs)
                negotiate(peer, offer.mediaBinding, local, current)
                check(!socket.isClosed && current())
                return AacAudioChild(peer, offer.mediaBinding, true, current)
            } catch (e: Exception) { socket.close(); throw e }
            finally { alarm.cancel(false) }
        }
        fun listen(binding: MediaBinding, local: AacOptIn, current: () -> Boolean,
                   accepted: (AacAudioChild) -> Unit, failed: (Exception) -> Unit): AudioListener {
            val deadline = System.nanoTime() + 5_000_000_000L
            return AudioListener(binding.session, binding.request, current, { peer ->
                val alarm = AudioListener.alarms.schedule({ peer.close() },
                    (deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
                try {
                    negotiate(peer, binding, local, current)
                    check(current() && !peer.diagnosticSocket.isClosed && System.nanoTime() < deadline)
                    alarm.cancel(false)
                    accepted(AacAudioChild(peer, binding, false, current))
                } catch (e: Exception) { peer.close(); throw e }
                finally { alarm.cancel(false) }
            }, failed, binding.generation, binding.cause)
        }
    }
}
