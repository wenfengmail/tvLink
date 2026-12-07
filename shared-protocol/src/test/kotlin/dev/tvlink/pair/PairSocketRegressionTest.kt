package dev.tvlink.pair

import dev.tvlink.protocol.SecureLink
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicReference

class PairSocketRegressionTest {
    private class Store : TrustStore {
        val key=PairCrypto.generateIdentity()
        private val peers=HashMap<String,TrustedPeer>()
        override fun getOrCreateIdentity()=IdentityRecord(key.publicX509,"test")
        override fun listTrusted()=peers.values.toList()
        override fun findTrusted(identity: String)=peers[identity]
        override fun saveTrusted(peer: TrustedPeer) { peers[peer.identity]=peer }
        override fun forget(identity: String) { peers.remove(identity) }
        fun pin(other: Store,role: TrustedPeer.Role) { saveTrusted(TrustedPeer(other.key.fingerprint,other.key.publicX509,role,"peer",1,1,null)) }
    }
    private data class Outcome(val phone: PairEnrollment.EnrollmentResult?,val tv: PairEnrollment.EnrollmentResult?,val errors: List<Throwable>)
    private fun pair(p: Store=Store(),t: Store=Store(),mode: String="enroll",auto: Boolean=true,
        phoneAllow: ()->Boolean={true},tvAllow: ()->Boolean={true},echo: Boolean=false,
        mutate: (Byte,ByteArray)->ByteArray={_,b->b},expected: String?=t.key.fingerprint,
        sasBarrier: CountDownLatch?=null,disconnect: Boolean=false): Outcome {
        val server=ServerSocket(0,1,InetAddress.getLoopbackAddress())
        val sockets=CopyOnWriteArrayList<Socket>()
        val errors=CopyOnWriteArrayList<Throwable>()
        val phone=AtomicReference<PairEnrollment.EnrollmentResult>()
        val tv=AtomicReference<PairEnrollment.EnrollmentResult>()
        val pool=Executors.newFixedThreadPool(2)
        try {
            val responder=pool.submit {
                val socket=server.accept().also { sockets.add(it);it.soTimeout=2500 }
                val io=PairSocket(socket)
                try {
                    val result=PairEnrollment.tvEnroll(io,PairCrypto.JvmPlainSigner(t.key.privatePkcs8),t.key.publicX509,t,"TV",auto,
                        { sasBarrier?.countDown() },{tvAllow()})
                    tv.set(result);io.handoff()
                    if(echo) {
                        val link=SecureLink.wrapWithKeys(socket,result.sendKey,result.receiveKey,result.sessionId)
                        repeat(3) { n -> val m=link.read();assertEquals(SecureLink.Type.PING,m.type);assertEquals(n.toLong(),m.request)
                            link.write(SecureLink.Type.PING,m.request,m.bytes) }
                    }
                } catch(e: Throwable) { errors.add(e) } finally {io.close()}
            }
            val initiator=pool.submit {
                val socket=Socket(InetAddress.getLoopbackAddress(),server.localPort).also { sockets.add(it);it.soTimeout=2500 }
                val delegate=PairSocket(socket)
                val io=object: PairEnrollment.IO {
                    override fun send(type: Byte,payload: ByteArray)=delegate.send(type,mutate(type,payload))
                    override fun receive()=delegate.receive()
                }
                try {
                    val result=PairEnrollment.phoneEnroll(io,PairCrypto.JvmPlainSigner(p.key.privatePkcs8),p.key.publicX509,p,"Phone",expected,
                        { sasBarrier?.countDown() },{phoneAllow()},mode)
                    phone.set(result);delegate.handoff()
                    if(echo) {
                        val link=SecureLink.wrapWithKeys(socket,result.sendKey,result.receiveKey,result.sessionId)
                        repeat(3) { n -> val data=ByteArray(511+n) { (it+n).toByte() }
                            link.write(SecureLink.Type.PING,n.toLong(),data)
                            val m=link.read();assertEquals(n.toLong(),m.request);assertArrayEquals(data,m.bytes) }
                    }
                } catch(e: Throwable) { errors.add(e) } finally {delegate.close()}
            }
            if(disconnect) { assertTrue(sasBarrier!!.await(2,TimeUnit.SECONDS));sockets.forEach {it.close()} }
            initiator.get(5,TimeUnit.SECONDS);responder.get(5,TimeUnit.SECONDS)
            return Outcome(phone.get(),tv.get(),errors.toList())
        } finally { sockets.forEach {runCatching {it.close()} };server.close();pool.shutdownNow() }
    }
    private fun success(o: Outcome) {
        assertEquals(o.errors.toString(),0,o.errors.size);assertNotNull(o.phone);assertNotNull(o.tv)
        assertEquals(o.phone!!.sessionId,o.tv!!.sessionId);assertTrue(o.phone.sessionId.matches(Regex("[0-9A-F]{32}")))
        assertEquals(o.phone.sas,o.tv.sas);assertArrayEquals(o.phone.sendKey,o.tv.receiveKey)
        assertArrayEquals(o.phone.receiveKey,o.tv.sendKey);assertArrayEquals(o.phone.transcriptBytes,o.tv.transcriptBytes)
    }
    private fun rejected(o: Outcome) { assertNull(o.phone);assertNull(o.tv);assertEquals(2,o.errors.size) }
    @Test fun real_socket_handshake_then_bidirectional_encrypted_echo() { success(pair(echo=true)) }
    @Test fun both_pins_reconnect_without_prompts() {
        val p=Store();val t=Store();p.pin(t,TrustedPeer.Role.TV);t.pin(p,TrustedPeer.Role.PHONE)
        success(pair(p,t,"reconnect",phoneAllow={fail("phone prompt");false},tvAllow={fail("tv prompt");false},echo=true))
    }
    @Test fun one_side_forget_rejects_reconnect_then_enroll_requires_approval() {
        val p=Store();val t=Store();p.pin(t,TrustedPeer.Role.TV);t.pin(p,TrustedPeer.Role.PHONE)
        t.forget(p.key.fingerprint);rejected(pair(p,t,"reconnect"));rejected(pair(p,t,tvAllow={false}))
        success(pair(p,t))
        p.forget(t.key.fingerprint);rejected(pair(p,t,"reconnect"))
    }
    @Test fun trusted_auto_false_still_requires_tv_allow() {
        val p=Store();val t=Store();p.pin(t,TrustedPeer.Role.TV);t.pin(p,TrustedPeer.Role.PHONE)
        rejected(pair(p,t,"reconnect",auto=false,tvAllow={false}))
    }
    @Test fun tv_rejection_wakes_phone_pending_confirmation() {
        val start=System.nanoTime()
        rejected(pair(phoneAllow={Thread.sleep(4000);true},tvAllow={false}))
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start)<2500)
    }
    @Test fun phone_rejection_wakes_tv_pending_confirmation() {
        val start=System.nanoTime()
        rejected(pair(phoneAllow={false},tvAllow={Thread.sleep(4000);true}))
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start)<2500)
    }
    @Test fun cancelling_socket_wakes_both_confirmation_waits() {
        rejected(pair(phoneAllow={Thread.sleep(4000);true},tvAllow={Thread.sleep(4000);true},sasBarrier=CountDownLatch(2),disconnect=true))
    }
    @Test fun bogus_expected_identity_rejected() { rejected(pair(expected="00000000000000000000000000000000")) }
    @Test fun mode_and_role_tampering_rejected() {
        rejected(pair(mutate={type,b -> b.copyOf().apply { if(type==PairEnrollment.COMMIT) this[1]=7 }}))
        rejected(pair(mutate={type,b -> b.copyOf().apply { if(type==PairEnrollment.HELLO) this[1]=1 }}))
    }
    @Test fun commit_signature_nonce_and_trailing_bytes_tampering_rejected() {
        for(type in listOf(PairEnrollment.COMMIT,PairEnrollment.ACCEPT,PairEnrollment.HELLO)) {
            rejected(pair(mutate={kind,b -> if(kind==type) b.copyOf().apply {this[lastIndex]=(last().toInt() xor 1).toByte()} else b}))
        }
        rejected(pair(mutate={type,b -> if(type==PairEnrollment.HELLO) b+byteArrayOf(0) else b}))
    }
    @Test fun wrong_curve_and_fake_key_rejected() {
        val generator=java.security.KeyPairGenerator.getInstance("EC").apply {initialize(java.security.spec.ECGenParameterSpec("secp384r1"))}
        try {PairCrypto.parsePublicKey(generator.generateKeyPair().public.encoded);fail("wrong curve accepted")} catch(_:IllegalArgumentException) {}
        try {PairCrypto.parsePublicKey(ByteArray(91));fail("fake key accepted")} catch(_:java.security.GeneralSecurityException) {}
    }
    @Test fun replay_previous_signature_into_fresh_session_rejected() {
        val prior=AtomicReference<ByteArray>()
        success(pair(mutate={t,b -> if(t==PairEnrollment.ACCEPT && prior.get()==null) prior.set(b.copyOf());b}))
        rejected(pair(mutate={t,b -> if(t==PairEnrollment.ACCEPT) prior.get() else b}))
    }
    @Test fun bounded_frame_rejects_oversized_without_allocating_peer_length() {
        ServerSocket(0,1,InetAddress.getLoopbackAddress()).use { server ->
            Socket(InetAddress.getLoopbackAddress(),server.localPort).use { sender -> server.accept().use { receiver ->
                val io=PairSocket(receiver);try {
                    java.io.DataOutputStream(sender.getOutputStream()).apply {writeByte(1);writeInt(Int.MAX_VALUE);flush()}
                    try {io.receive();fail("oversize accepted")} catch(_:java.io.IOException) {}
                } finally {io.close()}
            } }
        }
    }
    @Test fun slow_peer_is_closed_by_total_budget_despite_partial_progress() {
        ServerSocket(0,1,InetAddress.getLoopbackAddress()).use { server ->
            Socket(InetAddress.getLoopbackAddress(),server.localPort).use { sender -> server.accept().use { receiver ->
                receiver.soTimeout=200
                val io=PairSocket(receiver,350)
                val pool=Executors.newSingleThreadScheduledExecutor()
                val start=System.nanoTime()
                try {
                    pool.scheduleAtFixedRate({runCatching {sender.getOutputStream().write(0);sender.getOutputStream().flush()}},0,100,TimeUnit.MILLISECONDS)
                    try {io.receive();fail("slow peer accepted")} catch(_:java.io.IOException) {}
                    assertTrue(receiver.isClosed)
                    assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start)<1500)
                } finally {pool.shutdownNow();io.close()}
            } }
        }
    }

    @Test fun initiator_connects_before_constructing_streams() {
        ServerSocket(0,1,InetAddress.getLoopbackAddress()).use { server ->
            Socket().use { socket ->
                val io=PairSocket.connect(socket,java.net.InetSocketAddress(InetAddress.getLoopbackAddress(),server.localPort),500)
                server.accept().use { receiver ->
                    try {
                        io.send(PairEnrollment.COMMIT,byteArrayOf(1,2,3))
                        val input=java.io.DataInputStream(receiver.getInputStream())
                        assertEquals(PairEnrollment.COMMIT,input.readByte());assertEquals(3,input.readInt())
                    } finally {io.close()}
                }
            }
        }
    }

}
