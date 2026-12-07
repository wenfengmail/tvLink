package dev.tvlink.protocol

import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** Exists only after the parent negotiated BOTH Debug opt-ins. TCP carries setup/close, never PCM. */
class UdpAudioTransport(private val binding: UdpAudioBinding, private val current: () -> Boolean) : Closeable {
    private var observer: AudioReceiveObserver? = null
    private val socket = DatagramSocket()
    private val closed = AtomicBoolean()
    private var started = false
    private var control: SecureLink? = null
    private var material: UdpAudioKeyMaterial? = null
    private var codec: UdpAudioCodec? = null
    private var reassembler: UdpAudioReassembler? = null
    var packets = 0L; private set
    val droppedChunks get() = reassembler?.droppedChunks ?: 0
    val rejectedPackets get() = reassembler?.rejectedPackets ?: 0
    val localPort get() = socket.localPort
    private fun context() = ByteBuffer.allocate(32).put(binding.parent).putLong(binding.request).putLong(binding.generation).array()
    @Synchronized private fun begin(peer: SecureLink) { check(!started && !closed.get() && current()); started = true; control = peer }
    private fun validate(msg: SecureLink.Message, type: SecureLink.Type, size: Int): ByteBuffer {
        require(msg.type == type && msg.request == binding.request && msg.bytes.size == size)
        val b = ByteBuffer.wrap(msg.bytes)
        require(ByteArray(32).also { b.get(it) }.contentEquals(context())) { "Wrong UDP parent binding" }
        check(current() && !closed.get())
        return b
    }
    private fun connect(peer: SecureLink, port: Int) {
        require(port in 1..65535)
        check(current() && !closed.get())
        socket.connect(InetSocketAddress(peer.diagnosticSocket.inetAddress, port))
        socket.soTimeout = 20
    }
    private fun handshake(peer: SecureLink, action: () -> Unit) {
        begin(peer)
        val alarm = AudioListener.alarms.schedule({ close(); peer.close() }, 5000, java.util.concurrent.TimeUnit.MILLISECONDS)
        try {
            action(); check(current() && !closed.get())
            // Only the authenticated audio child has completed UDP setup. Parent owns liveness.
            peer.diagnosticSocket.soTimeout = 0
        }
        catch (e: Exception) { close(); throw e }
        finally { alarm.cancel(false) }
    }
    fun phone(peer: SecureLink) = handshake(peer) {
        val request = context() + ByteBuffer.allocate(4).putInt(localPort).array()
        peer.write(SecureLink.Type.AUDIO_UDP_REQUEST, binding.request, request)
        val msg = peer.read()
        try {
            val b = validate(msg, SecureLink.Type.AUDIO_UDP_OFFER, 100)
            val port = b.int
            val imported = UdpAudioKeyMaterial.importAuthenticated(ByteArray(64).also { b.get(it) })
            synchronized(this) {
                if (closed.get() || !current()) { imported.close(); error("Cancelled UDP setup") }
                material = imported
                codec = UdpAudioCodec(imported, binding, UdpAudioDirection.PHONE_TO_TV, UdpAudioRole.SENDER)
            }
            connect(peer, port)
            peer.write(SecureLink.Type.AUDIO_UDP_READY, binding.request, context())
        } finally { msg.bytes.fill(0) }
    }
    fun tv(peer: SecureLink) = handshake(peer) {
        val msg = peer.read()
        val port = try { validate(msg, SecureLink.Type.AUDIO_UDP_REQUEST, 36).int } finally { msg.bytes.fill(0) }
        val fresh = UdpAudioKeyMaterial.fresh()
        synchronized(this) {
            if (closed.get() || !current()) { fresh.close(); error("Cancelled UDP setup") }
            material = fresh
            codec = UdpAudioCodec(fresh, binding, UdpAudioDirection.PHONE_TO_TV, UdpAudioRole.RECEIVER)
            reassembler = UdpAudioReassembler(codec!!, binding.generation)
        }
        connect(peer, port)
        val secret = fresh.exportAuthenticated()
        val offer = context() + ByteBuffer.allocate(4).putInt(localPort).array() + secret
        try { peer.write(SecureLink.Type.AUDIO_UDP_OFFER, binding.request, offer) }
        finally { secret.fill(0); offer.fill(0) }
        val ready = peer.read()
        try { validate(ready, SecureLink.Type.AUDIO_UDP_READY, 32) } finally { ready.bytes.fill(0) }
    }
    fun send(sequence: Long, receipt: Long, pcm: ByteArray) {
        check(current() && !closed.get())
        val fragments = codec!!.packetize(sequence, receipt, pcm)
        try {
            fragments.forEach { packet ->
                check(current() && !closed.get())
                socket.send(DatagramPacket(packet, packet.size)); packets++
            }
        } finally { fragments.forEach { it.fill(0) } }
    }
    /** Called by the receive owner only after authenticated UDP setup. */
    fun observe(observer: AudioReceiveObserver?) {
        check(started && reassembler!=null && current() && !closed.get() && this.observer==null)
        this.observer=observer
    }
    private var attempt = 0L
    private var previousEnd = 0L
    private val observation = LongArray(AudioReceiveObserver.WIDTH)
    private var acceptedAttempt = -1L
    val receiveAttempt get() = acceptedAttempt
    /** One bounded idle tick; caller retains the existing queue/player policy. */
    fun receive(): AudioPcm.Chunk? {
        val observationStart = if(observer!=null)System.nanoTime() else 0L
        val observing = observer?.beginAttempt(attempt+1) == true
        acceptedAttempt=-1L
        val row = observation
        if (observing) {
            row.fill(0); row[0]=1; row[1]=++attempt; row[2]=previousEnd; row[3]=observationStart
            row[9]=-1; row[10]=-1; row[14]=binding.request; row[15]=binding.generation
            row[16]=if(current() && !closed.get()) 1 else 0
        }
        var outcome=6L
        var bytes: ByteArray? = null
        try {
        check(current() && !closed.get())
        bytes = ByteArray(UdpAudioCodec.MAX_DATAGRAM_BYTES + 1)
        val packet = DatagramPacket(bytes, bytes.size)
            if(observing) row[4]=System.nanoTime()
            try { socket.receive(packet); packets++ }
            finally { if(observing) row[5]=System.nanoTime() }
            if(observing) row[8]=packet.length.toLong()
            val rejects=rejectedPackets
            val clear = reassembler!!.receive(bytes.copyOf(packet.length), System.nanoTime())
            if(observing) row[6]=System.nanoTime()
            outcome=if(clear!=null) 2 else if(rejectedPackets>rejects) 4 else 1
            if (closed.get() || !current()) { outcome=5;clear?.pcm?.fill(0); return null }
            if(observing && clear!=null) { row[9]=clear.sequence;row[10]=clear.sourceNs }
            return clear
        } catch (_: SocketTimeoutException) {
            outcome=3;reassembler?.expire(System.nanoTime());return null
        } finally {
            bytes?.fill(0)
            if(observing) {
                val valid=current() && !closed.get()
                if(!valid) outcome=5
                row[7]=System.nanoTime();previousEnd=row[7];row[11]=packets
                row[12]=droppedChunks;row[13]=rejectedPackets;row[17]=if(valid)1 else 0;row[18]=outcome
                if(outcome!=2L) { row[9]=-1;row[10]=-1 }
                if(runCatching { observer?.endAttempt(row) == true }.getOrDefault(false))acceptedAttempt=attempt
            }
        }
    }
    @Synchronized override fun close() {
        if (!closed.compareAndSet(false, true)) return
        socket.close(); runCatching { control?.close() }; reassembler?.close(); codec?.close(); material?.close()
    }
    companion object {
        fun enabled(localDebugOptIn: Boolean, remoteDebugOptIn: Boolean, currentParent: Boolean, generation: Long) =
            localDebugOptIn && remoteDebugOptIn && currentParent && generation == 1L
        fun binding(session: String, request: Long, generation: Long): UdpAudioBinding {
            require(session.matches(Regex("[0-9A-F]{32}")))
            return UdpAudioBinding(ByteArray(16) { session.substring(it * 2, it * 2 + 2).toInt(16).toByte() }, request, generation)
        }
    }
}
