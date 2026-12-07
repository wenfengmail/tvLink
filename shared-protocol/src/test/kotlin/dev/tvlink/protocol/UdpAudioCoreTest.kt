package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer

class UdpAudioCoreTest {
    private val parent = ByteArray(16) { it.toByte() }
    private val pcm = ByteArray(1920) { (it % 251).toByte() }
    private val binding get() = UdpAudioBinding(parent, 7, 3)
    private class Fixture(val material: UdpAudioKeyMaterial, val sender: UdpAudioCodec,
                          val receiver: UdpAudioCodec, val reassembler: UdpAudioReassembler) : AutoCloseable {
        override fun close() { reassembler.close(); sender.close(); material.close() }
    }
    private fun fixture(): Fixture {
        val m = UdpAudioKeyMaterial.fresh()
        val s = UdpAudioCodec(m, binding, UdpAudioDirection.PHONE_TO_TV, UdpAudioRole.SENDER)
        val r = UdpAudioCodec(m, binding, UdpAudioDirection.PHONE_TO_TV, UdpAudioRole.RECEIVER)
        return Fixture(m, s, r, UdpAudioReassembler(r, 3))
    }
    @Test fun twoFragmentsPreservePcmAndReceipt(): Unit = fixture().use { f ->
        val packets = f.sender.packetize(0, 123456789, pcm)
        assertEquals(2, packets.size)
        packets.forEach { assertEquals(1044, it.size); assertTrue(it.size <= 1200) }
        assertNull(f.reassembler.receive(packets[0], 0))
        val c = f.reassembler.receive(packets[1], 1)!!
        assertArrayEquals(pcm, c.pcm); assertEquals(123456789L, c.sourceNs)
        assertEquals(0L, c.sequence); assertEquals(3L, c.generation)
        assertEquals(0, f.reassembler.pendingChunks)
    }
    @Test fun fragmentReorderingIsAcceptedWithinReplayWindow(): Unit = fixture().use { f ->
        val p = f.sender.packetize(4, 8, pcm)
        assertNull(f.reassembler.receive(p[1], 0))
        assertArrayEquals(pcm, f.reassembler.receive(p[0], 1)!!.pcm)
    }
    @Test fun missingFragmentExpiresAtExactly80msAndCannotReopen(): Unit = fixture().use { f ->
        val p = f.sender.packetize(1, 8, pcm)
        assertNull(f.reassembler.receive(p[0], 0))
        f.reassembler.expire(79_999_999); assertEquals(1, f.reassembler.pendingChunks)
        f.reassembler.expire(80_000_000); assertEquals(0, f.reassembler.pendingChunks)
        assertEquals(1L, f.reassembler.droppedChunks)
        assertNull(f.reassembler.receive(p[1], 80_000_001))
        assertEquals(0, f.reassembler.pendingChunks)
    }
    @Test fun fourSlotLimitEvictsOldestWithoutWaiting(): Unit = fixture().use { f ->
        val p = (0L..4L).map { f.sender.packetize(it, 8, pcm) }
        for (i in 0..3) assertNull(f.reassembler.receive(p[i][0], i.toLong()))
        assertEquals(4, f.reassembler.pendingChunks)
        assertNull(f.reassembler.receive(p[4][0], 4))
        assertEquals(4, f.reassembler.pendingChunks); assertEquals(1L, f.reassembler.droppedChunks)
        assertNull(f.reassembler.receive(p[0][1], 5))
        assertArrayEquals(pcm, f.reassembler.receive(p[4][1], 6)!!.pcm)
        assertEquals(0, f.reassembler.pendingChunks); assertEquals(4L, f.reassembler.droppedChunks)
    }
    @Test fun newerCompleteChunkDropsOldIncompleteAndLateComplete(): Unit = fixture().use { f ->
        val old = f.sender.packetize(1, 8, pcm); val new = f.sender.packetize(2, 9, pcm)
        assertNull(f.reassembler.receive(old[0], 0)); assertNull(f.reassembler.receive(new[0], 1))
        assertEquals(2L, f.reassembler.receive(new[1], 2)!!.sequence)
        assertNull(f.reassembler.receive(old[1], 3)); assertEquals(1L, f.reassembler.droppedChunks)
    }
    @Test fun malformedHeadersAndTagsAllocateNoSlots(): Unit = fixture().use { f ->
        val p = f.sender.packetize(0, 8, pcm)
        // Each AAD field and ciphertext/tag is independently tampered.
        for (offset in listOf(0, 4, 5, 6, 8, 24, 32, 40, 48, 56, 64, 65, 66, 68, 1043)) {
            val bad = p[0].copyOf(); bad[offset] = (bad[offset].toInt() xor 1).toByte()
            assertNull(f.reassembler.receive(bad, 0)); assertEquals(0, f.reassembler.pendingChunks)
        }
        for (size in listOf(0, 67, 1043, 1045, 1201)) {
            assertNull(f.reassembler.receive(p[0].copyOf(size), 0)); assertEquals(0, f.reassembler.pendingChunks)
        }
        assertNull(f.reassembler.receive(p[0], 1))
        assertNotNull(f.reassembler.receive(p[1], 2))
    }
    @Test fun wrongParentRequestGenerationDirectionAndFreshKeyAreRejected(): Unit = fixture().use { f ->
        val p = f.sender.packetize(0, 8, pcm)
        val wrongBindings = listOf(UdpAudioBinding(ByteArray(16), 7, 3),
            UdpAudioBinding(parent, 8, 3), UdpAudioBinding(parent, 7, 4))
        for (b in wrongBindings) {
            assertThrows(IllegalStateException::class.java) {
                UdpAudioCodec(f.material, b, UdpAudioDirection.PHONE_TO_TV, UdpAudioRole.RECEIVER)
            }
            UdpAudioKeyMaterial.fresh().use { other ->
                UdpAudioCodec(other, b, UdpAudioDirection.PHONE_TO_TV, UdpAudioRole.RECEIVER).use {
                    assertNull(it.authenticate(p[0]))
                }
            }
        }
        UdpAudioCodec(f.material, binding, UdpAudioDirection.TV_TO_PHONE, UdpAudioRole.RECEIVER).use {
            assertNull(it.authenticate(p[0]))
        }
        UdpAudioKeyMaterial.fresh().use { other ->
            UdpAudioCodec(other, binding, UdpAudioDirection.PHONE_TO_TV, UdpAudioRole.RECEIVER).use {
                assertNull(it.authenticate(p[0]))
            }
        }
        assertNull(f.reassembler.receive(p[0], 0)); assertNotNull(f.reassembler.receive(p[1], 1))
    }
    @Test fun replayAndUnauthenticatedHighNonceDoNotPolluteWindow(): Unit = fixture().use { f ->
        val p = f.sender.packetize(0, 8, pcm)
        val forged = p[0].copyOf(); ByteBuffer.wrap(forged).putLong(56, Long.MAX_VALUE)
        assertNull(f.reassembler.receive(forged, 0)); assertEquals(0, f.reassembler.pendingChunks)
        assertNull(f.reassembler.receive(p[0], 1)); assertNull(f.reassembler.receive(p[0], 2))
        assertNotNull(f.reassembler.receive(p[1], 3))
        assertNull(f.reassembler.receive(p[1], 4)); assertEquals(0, f.reassembler.pendingChunks)
    }
    @Test fun replayWindowIsBoundedAndAllows63Behind(): Unit = fixture().use { f ->
        val p = (0L..32L).map { f.sender.packetize(it, 8, pcm) }
        assertNotNull(f.receiver.authenticate(p[32][0])) // nonce 64
        assertNull(f.receiver.authenticate(p[0][0])) // 64 behind
        val fragment = f.receiver.authenticate(p[0][1])!! // 63 behind
        fragment.pcm.fill(0)
        assertNull(f.receiver.authenticate(p[0][1]))
    }
    @Test fun authenticatedDuplicateIndexAndReceiptMismatchCannotOverwrite(): Unit = fixture().use { f ->
        val p = f.sender.packetize(1, 8, pcm)
        val duplicate = f.sender.packetize(1, 8, ByteArray(1920))
        val mismatch = f.sender.packetize(1, 9, ByteArray(1920))
        assertNull(f.reassembler.receive(p[0], 0))
        assertNull(f.reassembler.receive(duplicate[0], 1))
        assertNull(f.reassembler.receive(mismatch[1], 2))
        assertArrayEquals(pcm, f.reassembler.receive(p[1], 3)!!.pcm)
    }
    @Test fun nonceOverflowFailsClosedBeforePartialChunk(): Unit = fixture().use { f ->
        val field = UdpAudioCodec::class.java.getDeclaredField("nextNonce").also { it.isAccessible = true }
        field.setLong(f.sender, Long.MAX_VALUE - 1)
        assertThrows(IllegalStateException::class.java) { f.sender.packetize(0, 8, pcm) }
        assertThrows(IllegalStateException::class.java) { f.sender.packetize(0, 8, pcm) }
        assertErased(f.sender, "key"); assertErased(f.sender, "nonceSalt")
    }
    private fun assertErased(instance: Any, name: String) {
        val field = instance.javaClass.getDeclaredField(name).also { it.isAccessible = true }
        assertTrue((field.get(instance) as ByteArray).all { it == 0.toByte() })
    }
    @Test fun closeErasesKeysAndPendingPcmAndPreventsOutput(): Unit = fixture().use { f ->
        val p = f.sender.packetize(0, 8, pcm)
        f.reassembler.receive(p[0], 0)
        val slotsField = UdpAudioReassembler::class.java.getDeclaredField("slots").also { it.isAccessible = true }
        val slot = (slotsField.get(f.reassembler) as Map<*, *>).values.first()!!
        val partsField = slot.javaClass.getDeclaredField("parts").also { it.isAccessible = true }
        val retained = (partsField.get(slot) as Array<*>)[0] as ByteArray
        f.reassembler.close(); f.reassembler.close()
        assertTrue(retained.all { it == 0.toByte() }); assertEquals(0, f.reassembler.pendingChunks)
        assertNull(f.reassembler.receive(p[1], 1)); assertErased(f.receiver, "key"); assertErased(f.receiver, "nonceSalt")
        f.material.close(); assertErased(f.material, "capability"); assertErased(f.material, "salt")
        assertThrows(IllegalStateException::class.java) {
            UdpAudioCodec(f.material, binding, UdpAudioDirection.PHONE_TO_TV, UdpAudioRole.SENDER)
        }
    }
    @Test fun rolesAndGenerationCannotBeRelabeled(): Unit = fixture().use { f ->
        assertThrows(IllegalStateException::class.java) { f.receiver.packetize(0, 0, pcm) }
        assertNull(f.sender.authenticate(f.sender.packetize(0, 0, pcm)[0]))
        assertThrows(IllegalArgumentException::class.java) { UdpAudioReassembler(f.receiver, 4) }
    }
    @Test fun senderRejectsInvalidPcmAndMetadata(): Unit = fixture().use { f ->
        assertThrows(IllegalArgumentException::class.java) { f.sender.packetize(-1, 0, pcm) }
        assertThrows(IllegalArgumentException::class.java) { f.sender.packetize(0, -1, pcm) }
        assertThrows(IllegalArgumentException::class.java) { f.sender.packetize(0, 0, ByteArray(1919)) }
    }
    @Test fun directionDerivationProducesDifferentCiphertextAtSameNonce() {
        UdpAudioKeyMaterial.fresh().use { m ->
            UdpAudioCodec(m, binding, UdpAudioDirection.PHONE_TO_TV, UdpAudioRole.SENDER).use { a ->
                UdpAudioCodec(m, binding, UdpAudioDirection.TV_TO_PHONE, UdpAudioRole.SENDER).use { b ->
                    assertFalse(a.packetize(0, 0, pcm)[0].copyOfRange(68, 1044)
                        .contentEquals(b.packetize(0, 0, pcm)[0].copyOfRange(68, 1044)))
                }
            }
        }
    }
    @Test fun sameCapabilityCannotRestartNonceOrReplayState(): Unit = fixture().use { f ->
        assertThrows(IllegalStateException::class.java) {
            UdpAudioCodec(f.material, binding, UdpAudioDirection.PHONE_TO_TV, UdpAudioRole.SENDER)
        }
        f.receiver.close()
        assertThrows(IllegalStateException::class.java) {
            UdpAudioCodec(f.material, binding, UdpAudioDirection.PHONE_TO_TV, UdpAudioRole.RECEIVER)
        }
    }
    @Test fun expiryErasesRetainedPcmAndMalformedPacketCannotEvictFourSlots(): Unit = fixture().use { f ->
        for (seq in 0L..3L) f.reassembler.receive(f.sender.packetize(seq, 0, pcm)[0], 0)
        val field = UdpAudioReassembler::class.java.getDeclaredField("slots").also { it.isAccessible = true }
        val retained = (field.get(f.reassembler) as Map<*, *>).values.map { slot ->
            val parts = slot!!.javaClass.getDeclaredField("parts").also { it.isAccessible = true }
            (parts.get(slot) as Array<*>)[0] as ByteArray
        }
        val bad = f.sender.packetize(4, 0, pcm)[0].also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        assertNull(f.reassembler.receive(bad, 1)); assertEquals(4, f.reassembler.pendingChunks)
        f.reassembler.expire(80_000_000)
        assertEquals(4L, f.reassembler.droppedChunks)
        assertTrue(retained.all { bytes -> bytes.all { it == 0.toByte() } })
    }
    @Test fun senderNonceIsMonotonicAcrossChunksAndReceiptIsAad(): Unit = fixture().use { f ->
        val packets = f.sender.packetize(0, 10, pcm) + f.sender.packetize(1, 11, pcm)
        packets.forEachIndexed { index, packet -> assertEquals(index.toLong(), ByteBuffer.wrap(packet).getLong(56)) }
        val bad = packets[0].copyOf(); ByteBuffer.wrap(bad).putLong(48, 11)
        assertNull(f.reassembler.receive(bad, 0)); assertEquals(0, f.reassembler.pendingChunks)
        assertNull(f.reassembler.receive(packets[0], 1)); assertEquals(10L, f.reassembler.receive(packets[1], 2)!!.sourceNs)
    }
    @Test fun realUdpLoopbackCompleteAndReordered(): Unit = fixture().use { f ->
        val loopback = InetAddress.getLoopbackAddress()
        DatagramSocket(0, loopback).use { receiver ->
            receiver.soTimeout = 2000
            DatagramSocket(0, loopback).use { sender ->
                for (seq in 0L..1L) {
                    val packets = f.sender.packetize(seq, 777 + seq, pcm)
                    val order = if (seq == 0L) listOf(0, 1) else listOf(1, 0)
                    for (i in order) sender.send(DatagramPacket(packets[i], packets[i].size, loopback, receiver.localPort))
                    var chunk: AudioPcm.Chunk? = null
                    repeat(2) {
                        val packet = DatagramPacket(ByteArray(1201), 1201)
                        receiver.receive(packet)
                        assertEquals(1044, packet.length)
                        chunk = f.reassembler.receive(packet.data.copyOfRange(packet.offset, packet.offset + packet.length), System.nanoTime()) ?: chunk
                    }
                    assertArrayEquals(pcm, chunk!!.pcm); assertEquals(seq, chunk!!.sequence)
                    assertEquals(777 + seq, chunk!!.sourceNs)
                }
            }
        }
    }
}
