package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class VideoRecoveryTest {
    private val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0x1e)
    private val pps = byteArrayOf(0, 0, 0, 1, 0x68, 0x01)
    private val idr = byteArrayOf(0, 0, 0, 1, 0x65, 0x11)
    private val delta = byteArrayOf(0, 0, 1, 0x41, 0x22)
    private val config get() = ProbeMedia.config(sps, pps)
    private fun frame(epoch: Long, id: Long, key: Boolean = false) = RecoveryVideo.parseFrame(
        RecoveryVideo.frame(epoch, id, id * 1000, if (key) idr else delta,
            if (key) RecoveryVideo.Kind.IDR else RecoveryVideo.Kind.DELTA))
    private fun drain(queue: RecoveringVideoQueue): List<RecoveringVideoQueue.Packet> {
        val result = mutableListOf<RecoveringVideoQueue.Packet>()
        while (true) { val packet = queue.poll() ?: break; result += packet; queue.complete(packet) }
        return result
    }
    private fun started(now: () -> Long = { 0L }): RecoveringVideoQueue = RecoveringVideoQueue(now).apply {
        start(ProbeMedia.Size(1920, 1080).encode(), config)
        offer(1, 1000, idr, RecoveryVideo.Kind.IDR); drain(this)
    }
    @Test fun `AVC flags and actual NAL type must agree BitsUT`() {
        assertEquals(RecoveryVideo.Kind.IDR, RecoveryVideo.kind(idr, 1))
        assertEquals(RecoveryVideo.Kind.DELTA, RecoveryVideo.kind(delta, 0))
        assertEquals(RecoveryVideo.Kind.CONFIG, RecoveryVideo.kind(sps + pps, 2))
        assertThrows(IllegalArgumentException::class.java) { RecoveryVideo.kind(delta, 1) }
        assertThrows(IllegalArgumentException::class.java) { RecoveryVideo.kind(idr, 0) }
        assertThrows(IllegalArgumentException::class.java) { RecoveryVideo.kind(idr, 2) }
        assertThrows(IllegalArgumentException::class.java) { RecoveryVideo.kind(idr, 5) }
        assertThrows(IllegalArgumentException::class.java) { RecoveryVideo.kind(byteArrayOf(0, 0, 0, 1, 0xe5.toByte()), 1) }
    }
    @Test fun `length prefixed AVC config and IDR are validated BitsUT`() {
        val lengthIdr = ByteBuffer.allocate(6).putInt(2).put(0x65).put(0x44).array()
        assertEquals(RecoveryVideo.Kind.IDR, RecoveryVideo.kind(lengthIdr, 1))
        assertThrows(IllegalArgumentException::class.java) { RecoveryVideo.kind(byteArrayOf(0, 0, 0, 9, 0x65), 1) }
        assertThrows(IllegalArgumentException::class.java) { RecoveryVideo.validateConfig(ProbeMedia.config(pps, sps)) }
    }
    @Test fun `version kind epoch and real config are strict BitsUT`() {
        val bytes = RecoveryVideo.frame(1, 9, 10, idr, RecoveryVideo.Kind.IDR)
        val record = RecoveryVideo.parseFrame(bytes)
        val output = ByteBuffer.allocateDirect(idr.size); record.frame.copyTo(output)
        output.flip(); assertArrayEquals(idr, ByteArray(output.remaining()).also { output.get(it) })
        assertEquals(1L, record.epoch); assertEquals(9L, record.frame.id)
        assertThrows(IllegalArgumentException::class.java) { RecoveryVideo.parseFrame(bytes.copyOf().apply { this[3] = 1 }) }
        assertThrows(IllegalArgumentException::class.java) { RecoveryVideo.parseConfig(RecoveryVideo.config(1, config).copyOf().apply { this[3] = 1 }) }
        assertThrows(IllegalArgumentException::class.java) { RecoveryVideo.parseConfig(config) }
        assertThrows(IllegalArgumentException::class.java) { RecoveryVideo.parseResync(ByteArray(12)) }
    }
    @Test fun `startup accepts config then IDR and never starts with delta BitsUT`() {
        val queue = RecoveringVideoQueue { 0 }
        queue.start(ProbeMedia.Size(1920, 1080).encode(), config)
        assertTrue(queue.takeSync()); assertFalse(queue.takeSync())
        queue.offer(1, 1000, delta, RecoveryVideo.Kind.DELTA)
        queue.offer(2, 2000, idr, RecoveryVideo.Kind.IDR)
        val records = drain(queue)
        assertEquals(listOf(SecureLink.Type.START, SecureLink.Type.CONFIG, SecureLink.Type.FRAME), records.map { it.type })
        val receiver = RecoveryReceiver { 0 }
        receiver.config(records[1].bytes)
        assertTrue(receiver.frame(RecoveryVideo.parseFrame(records[2].bytes)))
        assertTrue(checkNotNull(queue.snapshot(true)).contains("dropped=1"))
    }
    @Test fun `overflow clears all unsent deltas while in flight is accounted BitsUT`() {
        val queue = started()
        for (id in 2L..5L) queue.offer(id, id*1000, delta, RecoveryVideo.Kind.DELTA)
        val writing = checkNotNull(queue.poll())
        queue.offer(6, 6000, delta, RecoveryVideo.Kind.DELTA)
        assertEquals(2L, queue.currentEpoch)
        assertEquals(config.size + writing.bytes.size, queue.retainedBytes)
        assertTrue(checkNotNull(queue.snapshot(true)).contains("dropped=4"))
        queue.offer(7, 7000, idr, RecoveryVideo.Kind.IDR)
        assertTrue(queue.retainedBytes <= SecureLink.MAX_PAYLOAD)
        queue.complete(writing)
        val remaining = drain(queue)
        assertEquals(2, remaining.size)
        assertEquals(SecureLink.Type.CONFIG, remaining[0].type)
        assertEquals(7L, RecoveryVideo.parseFrame(remaining[1].bytes).frame.id)
    }
    @Test fun `discarding an unpublished CONFIG does not skip receiver epoch BitsUT`() {
        val queue = RecoveringVideoQueue { 0 }
        queue.start(ProbeMedia.Size(1920,1080).encode(),config)
        queue.offer(1,1000,idr,RecoveryVideo.Kind.IDR)
        queue.offer(2,2000,delta,RecoveryVideo.Kind.DELTA)
        queue.offer(3,3000,delta,RecoveryVideo.Kind.DELTA)
        assertEquals(1L,queue.currentEpoch)
        queue.offer(4,4000,idr,RecoveryVideo.Kind.IDR)
        val records = drain(queue)
        val receiver = RecoveryReceiver { 0 }
        receiver.config(records.first { it.type == SecureLink.Type.CONFIG }.bytes)
        assertTrue(receiver.frame(RecoveryVideo.parseFrame(records.last().bytes)))
        assertEquals(1L,queue.currentEpoch)
        assertTrue(checkNotNull(queue.snapshot(true)).contains("attempts=1"))
    }
    @Test fun `published config with discarded IDR creates exactly next epoch BitsUT`() {
        var ns = 0L
        val queue = RecoveringVideoQueue { ns }
        queue.start(ProbeMedia.Size(1920,1080).encode(),config)
        queue.offer(1,1000,idr,RecoveryVideo.Kind.IDR)
        val start = checkNotNull(queue.poll()); queue.complete(start)
        val configPacket = checkNotNull(queue.poll()); queue.complete(configPacket)
        val receiver = RecoveryReceiver { ns }; receiver.config(configPacket.bytes)
        ns = 200_000_000L; assertNull(queue.poll())
        queue.offer(2,2000,idr,RecoveryVideo.Kind.IDR)
        val records = drain(queue); receiver.config(records[0].bytes)
        assertTrue(receiver.frame(RecoveryVideo.parseFrame(records[1].bytes)))
        assertEquals(2L,queue.currentEpoch)
    }
    @Test fun `exact queued age discards chain and waits IDR BitsUT`() {
        var ns = 0L
        val queue = started { ns }
        queue.offer(2, 2000, delta, RecoveryVideo.Kind.DELTA)
        ns = 200_000_000L
        assertNull(queue.poll())
        assertEquals(2L, queue.currentEpoch)
        assertEquals(config.size, queue.retainedBytes)
        queue.offer(3, 3000, delta, RecoveryVideo.Kind.DELTA)
        assertNull(queue.poll())
        queue.offer(4, 4000, idr, RecoveryVideo.Kind.IDR)
        assertEquals(2, drain(queue).size)
    }
    @Test fun `bytes remain bounded including config and in flight BitsUT`() {
        val queue = started()
        val large = byteArrayOf(0,0,0,1,0x41) + ByteArray(1_100_000)
        queue.offer(2, 2000, large, RecoveryVideo.Kind.DELTA)
        val writing = checkNotNull(queue.poll())
        queue.offer(3, 3000, large, RecoveryVideo.Kind.DELTA)
        assertEquals(2L, queue.currentEpoch)
        assertTrue(queue.retainedBytes <= SecureLink.MAX_PAYLOAD)
        queue.close(); assertEquals(writing.bytes.size, queue.retainedBytes)
        queue.complete(writing); assertEquals(0, queue.retainedBytes)
    }
    @Test fun `one pending sync and rate limit ignore duplicate and stale requests BitsUT`() {
        var ns = 0L
        val queue = started { ns }
        queue.requestSync(1)
        queue.requestSync(1)
        assertEquals(2L, queue.currentEpoch)
        assertTrue(queue.takeSync()); assertFalse(queue.takeSync())
        queue.requestSync(1); queue.requestSync(2)
        assertFalse(queue.takeSync())
        queue.offer(2, 2000, idr, RecoveryVideo.Kind.IDR); drain(queue)
        queue.requestSync(2)
        assertFalse(queue.takeSync())
        ns = 250_000_000L
        assertTrue(queue.takeSync()); assertFalse(queue.takeSync())
        assertThrows(IllegalStateException::class.java) { queue.requestSync(4) }
    }
    @Test fun `wait timeout is exact and third recovery fails without spinning BitsUT`() {
        var ns = 0L
        val queue = started { ns }
        queue.requestSync(1)
        ns = RecoveringVideoQueue.WAIT_NS
        assertThrows(IllegalStateException::class.java) { queue.tick() }
        ns = 0
        val limited = started { ns }
        for (epoch in 1L..2L) {
            limited.requestSync(epoch)
            limited.offer(epoch+1, (epoch+1)*1000, idr, RecoveryVideo.Kind.IDR)
            drain(limited)
        }
        assertThrows(IllegalStateException::class.java) { limited.requestSync(3) }
        ns = 10_000_000_000L
        limited.requestSync(3)
        assertEquals(4L, limited.currentEpoch)
    }
    @Test fun `receiver rejects delta without IDR and any dependency gap BitsUT`() {
        val receiver = RecoveryReceiver { 0 }
        assertThrows(IllegalStateException::class.java) { receiver.frame(frame(1,1,true)) }
        receiver.config(RecoveryVideo.config(1,config))
        assertThrows(IllegalStateException::class.java) { receiver.frame(frame(1,1)) }
        assertTrue(receiver.frame(frame(1,2,true)))
        assertThrows(IllegalStateException::class.java) { receiver.frame(frame(1,4)) }
        assertTrue(receiver.frame(frame(1,3)))
        assertThrows(IllegalStateException::class.java) { receiver.config(RecoveryVideo.config(1,config)) }
        assertThrows(IllegalStateException::class.java) { receiver.config(RecoveryVideo.config(3,config)) }
    }
    @Test fun `expired receiver epoch rejects old chain until next config and IDR BitsUT`() {
        val receiver = RecoveryReceiver { 0 }
        receiver.config(RecoveryVideo.config(1,config)); assertTrue(receiver.frame(frame(1,1,true)))
        assertEquals(1L,receiver.invalidate(1)); assertEquals(1L,receiver.invalidate(1))
        assertFalse(receiver.frame(frame(1,2)))
        receiver.config(RecoveryVideo.config(2,config))
        assertFalse(receiver.frame(frame(1,3)))
        assertThrows(IllegalStateException::class.java) { receiver.frame(frame(2,4)) }
        assertTrue(receiver.frame(frame(2,5,true)))
        assertTrue(receiver.frame(frame(2,6)))
        assertThrows(IllegalStateException::class.java) { receiver.frame(frame(2,6)) }
    }
    @Test fun `CONFIG does not extend receiver recovery deadline BitsUT`() {
        var ns = 0L
        val receiver = RecoveryReceiver { ns }
        receiver.config(RecoveryVideo.config(1,config)); receiver.frame(frame(1,1,true))
        receiver.invalidate(1)
        ns = 1_400_000_000L; receiver.config(RecoveryVideo.config(2,config))
        ns = 1_500_000_000L
        assertThrows(IllegalStateException::class.java) { receiver.frame(frame(2,2,true)) }
        assertTrue(checkNotNull(receiver.snapshot(true)).contains("FAILED_WAIT_TIMEOUT"))
    }
    @Test fun `receiver wait and attempts are bounded BitsUT`() {
        var ns = 0L
        val receiver = RecoveryReceiver { ns }
        receiver.config(RecoveryVideo.config(1,config))
        ns = RecoveringVideoQueue.WAIT_NS
        assertThrows(IllegalStateException::class.java) { receiver.tick() }
        val limited = RecoveryReceiver { 0 }
        limited.config(RecoveryVideo.config(1,config)); limited.frame(frame(1,1,true))
        for (epoch in 1L..2L) {
            limited.invalidate(epoch)
            limited.config(RecoveryVideo.config(epoch+1,config)); limited.frame(frame(epoch+1,epoch+1,true))
        }
        assertThrows(IllegalStateException::class.java) { limited.invalidate(3) }
    }
    @Test fun `cancel disconnect return cannot revive a closed epoch or new request BitsUT`() {
        val old = started()
        old.requestSync(1); old.close()
        assertFalse(old.takeSync()); old.requestSync(2)
        assertNull(old.copyIfOpen { fail("closed producer copied output"); idr })
        old.offer(2,2000,idr,RecoveryVideo.Kind.IDR); assertNull(old.poll())
        assertEquals(0,old.retainedBytes)
        val oldReceiver = RecoveryReceiver { 0 }
        oldReceiver.config(RecoveryVideo.config(1,config)); oldReceiver.close()
        assertThrows(IllegalStateException::class.java) { oldReceiver.frame(frame(1,1,true)) }
        assertThrows(IllegalStateException::class.java) { oldReceiver.config(RecoveryVideo.config(2,config)) }
        val fresh = started(); assertEquals(1L,fresh.currentEpoch)
        assertThrows(IllegalStateException::class.java) { fresh.requestSync(2) }
    }
    @Test(timeout=10000) fun `real authenticated video resync on control recovers only with config IDR BitsUT`() {
        val executor = Executors.newCachedThreadPool()
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val code = SecureLink.newCode()
            val pending = executor.submit<SecureLink> { SecureLink.authenticate(server.accept(),code,false) }
            try {
                SecureLink.authenticate(Socket(server.inetAddress,server.localPort),code,true).use { phone ->
                    pending.get(2,TimeUnit.SECONDS).use { tv ->
                        val admitted = CompletableFuture<SecureLink>()
                        VideoListener(tv.sessionId,71,{true},{admitted.complete(it)},{admitted.completeExceptionally(it)}).use { listener ->
                            listener.start(); tv.write(SecureLink.Type.VIDEO_OFFER,71,listener.offer.encode())
                            val offerRecord = phone.read()
                            val offer = VideoOffer.parse(offerRecord.bytes,phone.sessionId,71)
                            offer.connect(Socket(),server.inetAddress,5000).use { video ->
                                admitted.get(2,TimeUnit.SECONDS).use { sink ->
                                    val queue = RecoveringVideoQueue { 0 }
                                    val receiver = RecoveryReceiver { 0 }
                                    queue.start(ProbeMedia.Size(1920,1080).encode(),config)
                                    queue.offer(1,1000,idr,RecoveryVideo.Kind.IDR)
                                    for (packet in drain(queue)) {
                                        video.write(packet.type,71,packet.bytes,packet.frame)
                                        val record = sink.read(); assertEquals(71L,record.request)
                                        when(record.type) {
                                            SecureLink.Type.CONFIG -> receiver.config(record.bytes)
                                            SecureLink.Type.FRAME -> assertTrue(receiver.frame(RecoveryVideo.parseFrame(record.bytes)))
                                            else -> assertEquals(SecureLink.Type.START,record.type)
                                        }
                                    }
                                    tv.write(SecureLink.Type.VIDEO_RESYNC,71,RecoveryVideo.resync(receiver.invalidate(1)))
                                    val resync = phone.read()
                                    assertEquals(SecureLink.Type.VIDEO_RESYNC,resync.type)
                                    queue.requestSync(RecoveryVideo.parseResync(resync.bytes)); assertTrue(queue.takeSync())
                                    queue.offer(2,2000,delta,RecoveryVideo.Kind.DELTA); assertNull(queue.poll())
                                    queue.offer(3,3000,idr,RecoveryVideo.Kind.IDR)
                                    val recovered = drain(queue); assertEquals(2,recovered.size)
                                    for(packet in recovered) {
                                        video.write(packet.type,71,packet.bytes,packet.frame)
                                        val record = sink.read()
                                        if(record.type == SecureLink.Type.CONFIG) receiver.config(record.bytes)
                                        else assertTrue(receiver.frame(RecoveryVideo.parseFrame(record.bytes)))
                                    }
                                    phone.write(SecureLink.Type.PING); assertEquals(SecureLink.Type.PING,tv.read().type)
                                    tv.write(SecureLink.Type.PING); assertEquals(SecureLink.Type.PING,phone.read().type)
                                    println("socketRecovery sessionRequestBound=true epoch=2 dropped=1 configBeforeValidatedIdr=true controlAlive=true codecAndPanel=unverified liveDevices=0")
                                    queue.close(); receiver.close()
                                }
                            }
                            offer.erase()
                        }
                    }
                }
            } finally { code.fill(0); executor.shutdownNow() }
        }
    }
}
