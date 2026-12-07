package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class AacCoreTest {
    private val binding = MediaBinding("A".repeat(32), 7, 2, MediaBinding.Cause.WRITE)
    private val yes = AacOptIn(true, true, true)
    private fun au(seq: Long = 0, sample: Long = 0, ns: Long = 100) = AacFormat.Au(seq, sample, ns, byteArrayOf(1, 2, 3))
    private fun config() = SecureLink.Message(SecureLink.Type.AAC_CONFIG, 7, AacFormat.config(binding))
    private fun message(a: AacFormat.Au) = SecureLink.Message(SecureLink.Type.AAC_AU, 7, AacFormat.encode(binding, a))
    @Test fun `default and every missing optin decline AAC including UDP`() {
        assertTrue(AacOptIn.agreed(yes, yes, true))
        for (no in listOf(AacOptIn(false,true,true), AacOptIn(true,false,true), AacOptIn(true,true,false), yes.copy(udp=true))) {
            assertFalse(AacOptIn.agreed(no,yes,true)); assertFalse(AacOptIn.agreed(yes,no,true))
        }
        assertFalse(AacOptIn.agreed(yes,yes,false))
        assertEquals(yes,AacOptIn.parse(yes.hello(binding),binding))
        val invalid=yes.hello(binding); invalid[invalid.lastIndex]=2
        assertThrows(IllegalArgumentException::class.java) { AacOptIn.parse(invalid,binding) }
        assertThrows(IllegalArgumentException::class.java) { AacOptIn.parse(yes.hello(binding),binding.copy(generation=3)) }
    }
    @Test fun `config fixes LC 48k stereo 192k ASC and rejects changed fields or trailing bytes`() {
        val valid=AacFormat.config(binding); AacFormat.parseConfig(valid,binding)
        for (offset in listOf(MediaBinding.SIZE+3,MediaBinding.SIZE+7,MediaBinding.SIZE+11,MediaBinding.SIZE+15,MediaBinding.SIZE+19,valid.lastIndex)) {
            val bad=valid.copyOf(); bad[offset]=(bad[offset].toInt() xor 1).toByte()
            assertThrows(IllegalArgumentException::class.java) { AacFormat.parseConfig(bad,binding) }
        }
        assertThrows(IllegalArgumentException::class.java) { AacFormat.parseConfig(valid+0,binding) }
    }
    @Test fun `AU roundtrip rejects request generation sizes clock and sample alignment`() {
        val bytes=AacFormat.encode(binding,au()); val parsed=AacFormat.parse(bytes,binding)
        assertArrayEquals(au().payload,parsed.payload);assertEquals(100,parsed.sourceReceiptNs)
        assertThrows(IllegalArgumentException::class.java) { AacFormat.parse(bytes,binding.copy(request=8)) }
        assertThrows(IllegalArgumentException::class.java) { AacFormat.parse(bytes,binding.copy(generation=3)) }
        assertThrows(IllegalArgumentException::class.java) { AacFormat.parse(bytes.copyOf(bytes.size-1),binding) }
        assertThrows(IllegalArgumentException::class.java) { AacFormat.parse(bytes+0,binding) }
        for (bad in listOf(au(-1),au(sample=1),au(ns=-1),au().copy(payload=byteArrayOf()),au().copy(payload=ByteArray(2049)))) {
            assertThrows(IllegalArgumentException::class.java) { AacFormat.encode(binding,bad) }
        }
    }
    @Test fun `config once before AU sequence samples and receipts remain monotonic after rejection`() {
        val gate=AacReceiveGate(binding) { true }
        assertThrows(IllegalStateException::class.java) { gate.accept(message(au())) }
        assertNull(gate.accept(config()))
        assertThrows(IllegalStateException::class.java) { gate.accept(config()) }
        assertNotNull(gate.accept(message(au())))
        for (bad in listOf(au(),au(1,0),au(1,1024,99))) {
            assertThrows(IllegalArgumentException::class.java) { gate.accept(message(bad)) }
        }
        assertNotNull(gate.accept(message(au(2,2048,200)))) // Explicit gaps may represent dropped AUs.
    }
    @Test fun `revocation close wrong request and non audio types cannot revive gate`() {
        val current=AtomicBoolean(true);val gate=AacReceiveGate(binding) { current.get() }
        assertThrows(IllegalArgumentException::class.java) { gate.accept(config().copy(request=8)) }
        for (type in listOf(SecureLink.Type.CONFIG,SecureLink.Type.FRAME,SecureLink.Type.AUDIO_PCM,SecureLink.Type.AAC_HELLO)) {
            assertThrows(IllegalStateException::class.java) { gate.accept(config().copy(type=type)) }
        }
        gate.accept(config());current.set(false)
        assertThrows(IllegalStateException::class.java) { gate.accept(message(au())) }
        current.set(true)
        assertThrows(IllegalStateException::class.java) { gate.accept(message(au())) }
        gate.close()
    }
    @Test fun `480 sample blocks accumulate exactly with receipt timestamps without padding tail`() {
        val acc=AacPcmAccumulator();val original=ArrayList<Byte>();val frames=ArrayList<AacPcmAccumulator.Frame>()
        for(i in 0 until 7) {
            val pcm=ByteArray(AudioPcm.FRAME_BYTES) { ((i*19+it)%127).toByte() };original.addAll(pcm.toList())
            acc.append(pcm,1_000_000L+i*10_000_000L)?.let { frames.add(it) }
        }
        assertEquals(3,frames.size);assertEquals(288,acc.tailSamples)
        assertArrayEquals(original.take(3*4096).toByteArray(),frames.flatMap { it.pcm.toList() }.toByteArray())
        for(i in frames.indices) { assertEquals(i*1024L,frames[i].sampleIndex);assertEquals(1_000_000L+AacFormat.sampleOffsetNs(i*1024L),frames[i].sourceReceiptNs) }
        acc.close();assertEquals(0,acc.tailSamples)
        assertThrows(IllegalStateException::class.java) { acc.append(ByteArray(1920),0) }
    }
    @Test fun `clock rational conversion long duration malformed PCM and backwards receipt rejected`() {
        assertEquals(1_000_000_000L,AacFormat.sampleOffsetNs(48000))
        assertEquals(21_333_333L,AacFormat.sampleOffsetNs(1024))
        assertThrows(ArithmeticException::class.java) { AacFormat.sampleOffsetNs(Long.MAX_VALUE) }
        val acc=AacPcmAccumulator();acc.append(ByteArray(1920),100)
        assertThrows(IllegalArgumentException::class.java) { acc.append(ByteArray(1920),99) }
        assertThrows(IllegalArgumentException::class.java) { acc.append(ByteArray(1919),101) };acc.close()
    }
    @Test fun `queue includes inflight maximum64ms drops fourth and erases owned media on cleanup`() {
        val queue=AacAuQueue();val input=au()
        assertTrue(queue.offer(input));val claimed=queue.claim()!!
        input.payload.fill(9);assertEquals(1,claimed.payload[0].toInt())
        assertTrue(queue.offer(au(1,1024)));assertTrue(queue.offer(au(2,2048)))
        assertFalse(queue.offer(au(3,3072)));assertEquals(1,queue.drops)
        assertThrows(IllegalStateException::class.java) { queue.claim() }
        assertThrows(IllegalStateException::class.java) { queue.release(au()) }
        queue.release(claimed);assertArrayEquals(ByteArray(3),claimed.payload)
        val second=queue.claim()!!;queue.close();assertArrayEquals(ByteArray(3),second.payload)
        assertThrows(IllegalStateException::class.java) { queue.offer(au()) }
        assertEquals(64_000_000L,AacFormat.sampleOffsetNs(AacFormat.QUEUE_SLOTS*1024L))
    }
    @Test fun `existing record ordinal mapping unchanged new types appended`() {
        assertEquals(0,SecureLink.Type.PING.ordinal);assertEquals(38,SecureLink.Type.AUDIO_BIND.ordinal)
        assertEquals(43,SecureLink.Type.AUDIO_UDP_READY.ordinal);assertEquals(44,SecureLink.Type.AAC_HELLO.ordinal)
    }
}
