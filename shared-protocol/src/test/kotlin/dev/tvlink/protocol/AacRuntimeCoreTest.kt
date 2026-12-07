package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test

class AacRuntimeCoreTest {
    private fun au(sequence: Long = 0) = AacFormat.Au(sequence, sequence * 1024, 100, byteArrayOf(1, 2, 3))
    @Test fun `source gap discards tail and preserves exact source sample count`() {
        val source = AacSourceFrames()
        assertNull(source.append(0, 100, ByteArray(1920) { 1 }))
        assertNull(source.append(2, 200, ByteArray(1920) { 2 }))
        assertNull(source.append(3, 300, ByteArray(1920) { 3 }))
        val frame = source.append(4, 400, ByteArray(1920) { 4 })!!
        assertEquals(960L, frame.sourceSample)
        assertEquals(480L, source.missingSourceSamples)
        assertEquals(480L, source.discardedTailSamples)
        assertEquals(0L, frame.ordinal)
        assertEquals(200L, frame.receiptNs)
        assertFalse(frame.pcm.any { it == 1.toByte() })
        assertEquals(416, source.tailSamples)
        source.close(); assertEquals(896L, source.discardedTailSamples)
        assertThrows(IllegalStateException::class.java) { source.append(5, 500, ByteArray(1920)) }
    }
    @Test fun `continuous source bytes match without padding or invented samples`() {
        val source = AacSourceFrames(); val expected = ArrayList<Byte>(); val frames = ArrayList<AacSourceFrames.Frame>()
        for (i in 0 until 7) {
            val pcm = ByteArray(1920) { ((i * 19 + it) % 127).toByte() }; expected.addAll(pcm.toList())
            source.append(i.toLong(), 1_000_000L + i * 10_000_000L, pcm)?.let { frames.add(it) }
        }
        assertEquals(3, frames.size); assertEquals(288, source.tailSamples)
        assertArrayEquals(expected.take(12288).toByteArray(), frames.flatMap { it.pcm.toList() }.toByteArray())
        for (i in frames.indices) { assertEquals(i * 1024L, frames[i].sourceSample); assertEquals(i.toLong(), frames[i].ordinal) }
        assertEquals(0, source.missingSourceSamples); source.close()
    }
    @Test fun `source replay malformed blocks and arithmetic overflow reject`() {
        val source = AacSourceFrames(); source.append(1, 100, ByteArray(1920))
        assertThrows(IllegalArgumentException::class.java) { source.append(1, 100, ByteArray(1920)) }
        assertThrows(IllegalArgumentException::class.java) { source.append(2, -1, ByteArray(1920)) }
        assertThrows(IllegalArgumentException::class.java) { source.append(2, 100, ByteArray(1919)) }
        assertThrows(ArithmeticException::class.java) { source.append(Long.MAX_VALUE, 100, ByteArray(1920)) }
        source.close()
    }
    @Test fun `queue rejects exactly80ms and accepts just below ceiling`() {
        var now = 10L; val queue = AacTimedQueue { now }
        assertTrue(queue.offer(au())); now += AudioPcm.MAX_AGE_NS - 1
        val item = queue.claim()!!; assertTrue(queue.fresh(item))
        now++; assertFalse(queue.fresh(item)); queue.release(item)
        assertTrue(queue.offer(au(1))); now += AudioPcm.MAX_AGE_NS
        assertNull(queue.claim()); assertEquals(1L, queue.stale); queue.close()
    }
    @Test fun `phone queue preserves source age instead of restarting encoder delay budget`() {
        var now = 70_000_000L; val queue = AacTimedQueue { now }
        assertTrue(queue.offer(au(), 0)); now = 80_000_000L
        assertNull(queue.claim()); assertEquals(1L, queue.stale)
        assertFalse(queue.offer(au(1), 0)); assertEquals(2L, queue.stale)
        assertFalse(queue.offer(au(2), now + 1)); queue.close()
    }
    @Test fun `queue includes claim and close leaves active owner bytes until release`() {
        val queue = AacTimedQueue { 100 }
        val original = au(); assertTrue(queue.offer(original)); original.payload.fill(9)
        val claim = queue.claim()!!; assertEquals(1, claim.au.payload[0].toInt())
        assertTrue(queue.offer(au(1))); assertTrue(queue.offer(au(2))); assertFalse(queue.offer(au(3)))
        assertEquals(1L, queue.drops)
        queue.close(); assertArrayEquals(byteArrayOf(1, 2, 3), claim.au.payload)
        queue.release(claim); assertArrayEquals(ByteArray(3), claim.au.payload)
        assertNull(queue.claim()); assertFalse(queue.offer(au()))
        assertThrows(IllegalStateException::class.java) { queue.release(claim) }
    }
    @Test fun `config verifies actual CSD before producing protocol config`() {
        val binding = MediaBinding("A".repeat(32), 7, 1, MediaBinding.Cause.INITIAL)
        assertArrayEquals(AacFormat.config(binding), AacFormat.verifiedConfig(binding, byteArrayOf(0x11, 0x90.toByte())))
        assertThrows(IllegalArgumentException::class.java) { AacFormat.verifiedConfig(binding, byteArrayOf(0x12, 0x10)) }
        assertThrows(IllegalArgumentException::class.java) { AacFormat.verifiedConfig(binding, byteArrayOf()) }
    }
    @Test(timeout = 10000) fun `actual config rejects mismatch then crosses fresh authenticated loopback child`() {
        val binding = MediaBinding("B".repeat(32), 8, 1, MediaBinding.Cause.INITIAL)
        val yes = AacOptIn(true, true, true)
        val accepted = java.util.concurrent.CompletableFuture<AacAudioChild>()
        val listener = AacAudioChild.listen(binding, yes, { true }, { accepted.complete(it) }, { accepted.completeExceptionally(it) })
        val offer = AudioOffer.parse(listener.offer.encode(), binding.session, binding.request)
        val socket = java.net.Socket()
        try {
            listener.start()
            AacAudioChild.connect(offer, java.net.InetAddress.getLoopbackAddress(), yes, { true }, socket = socket).use { phone ->
                accepted.get(2, java.util.concurrent.TimeUnit.SECONDS).use { tv ->
                    assertThrows(IllegalArgumentException::class.java) { phone.sendActualConfig(byteArrayOf(0x12, 0x10)) }
                    phone.sendActualConfig(byteArrayOf(0x11, 0x90.toByte())); assertNull(tv.receive())
                    phone.send(au()); assertArrayEquals(byteArrayOf(1, 2, 3), tv.receive()!!.payload)
                }
            }
            assertTrue(socket.isClosed)
        } finally { socket.close(); offer.erase(); assertTrue(listener.closeAndAwait()) }
    }
}
