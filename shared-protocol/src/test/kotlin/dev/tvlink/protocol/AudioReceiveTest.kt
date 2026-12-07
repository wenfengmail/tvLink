package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.net.*
import java.io.StringWriter
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.nio.file.*

class AudioReceiveTest {
    @get:Rule val tmp = TemporaryFolder()
    @Test fun defaultFlagsAndCurrentOwnerAdmission() {
        for(enabled in listOf(false,true)) for(current in listOf(false,true)) {
            val gate=AudioTcpAdmission(true,enabled)
            assertEquals(enabled && current,gate.admit(true,"P","P",7,7,1,1,current))
            gate.close();assertFalse(gate.admit(true,"P","P",8,8,1,1,true))
        }
        val root=Paths.get(System.getProperty("user.dir")).let { if(Files.exists(it.resolve("phone")))it else it.parent }
        for((module,role) in listOf("phone" to "phone","tv-receiver" to "receiver")) {
            val source=Files.readString(root.resolve("$module/src/main/kotlin/dev/tvlink/$role/PairActivity.kt"))
            val branch=source.substringAfter("if (token != null) {").substringBefore("\n            }")
            assertTrue(branch.contains("AUDIO_RECEIVE_EXTRA,intent.getBooleanExtra"))
            assertFalse(source.substringBefore("if (token != null)").contains("AUDIO_RECEIVE_EXTRA"))
        }
    }
    @Test(timeout=8000) fun realAuthenticatedSocketAllAttempts() {
        val code=SecureLink.newCode();val pool=Executors.newFixedThreadPool(2)
        val rows=mutableListOf<LongArray>();val current=AtomicBoolean(true)
        try { ServerSocket(0,1,InetAddress.getLoopbackAddress()).use { server ->
            val accept=pool.submit<SecureLink> { SecureLink.authenticate(server.accept(),code,false) }
            SecureLink.authenticate(Socket(InetAddress.getLoopbackAddress(),server.localPort),code,true).use { phone ->
                accept.get(3,TimeUnit.SECONDS).use { tv ->
                    val b=UdpAudioTransport.binding("0123456789ABCDEF0123456789ABCDEF",7,1)
                    UdpAudioTransport(b) { true }.use { sender ->
                        UdpAudioTransport(b) { current.get() }.use { receiver ->
                            val ready=pool.submit { receiver.tv(tv) };sender.phone(phone);ready.get(3,TimeUnit.SECONDS)
                            assertNull(receiver.receive());assertEquals(0,rows.size)
                            val path=tmp.newFolder("loopback").toPath().resolve("loopback.csv")
                            val journal=AudioReceiveSpsc(output={ Files.newBufferedWriter(path) })
                            var sink=journal
                            receiver.observe(object : AudioReceiveObserver {
                                override val active=true
                                override fun beginAttempt(attempt: Long): Boolean {
                                    val admitted=sink.beginAttempt(attempt)
                                    if(attempt==5L)Thread { Thread.sleep(5);journal.close() }.start()
                                    return admitted
                                }
                                override fun endAttempt(row: LongArray): Boolean {
                                    rows.add(row.copyOf());val accepted=sink.endAttempt(row)
                                    if(row[18]==2L) { val h=LongArray(19);h[0]=2;h[1]=row[1];h[7]=System.nanoTime();h[9]=row[9];h[10]=-1;h[14]=7;h[15]=1;sink.handoff(h) }
                                    return accepted
                                }
                            })
                            assertNull(receiver.receive())
                            val pcm=ByteArray(1920) { (it%239).toByte() };sender.send(0,123,pcm)
                            assertNull(receiver.receive());assertNotNull(receiver.receive())
                            val socket=UdpAudioTransport::class.java.getDeclaredField("socket").apply { isAccessible=true }.get(sender) as DatagramSocket
                            socket.send(DatagramPacket(ByteArray(8),8));assertNull(receiver.receive())
                            // Controlled same-TV scheduling gap; not a network diagnosis.
                            Thread.sleep(35);assertNull(receiver.receive())
                            journal.close();assertTrue(journal.awaitSeal(2000))
                            sink=AudioReceiveSpsc(output={ Files.newBufferedWriter(path.resolveSibling("cancel-error.csv")) })
                            current.set(false);assertThrows(IllegalStateException::class.java) { receiver.receive() }
                            current.set(true)
                            val own=UdpAudioTransport::class.java.getDeclaredField("socket").apply { isAccessible=true }.get(receiver) as DatagramSocket
                            own.close();assertThrows(SocketException::class.java) { receiver.receive() }
                            assertEquals(listOf(3L,1L,2L,4L,3L,5L,6L),rows.map { it[18] })
                            assertTrue(rows[0][5]-rows[0][4]>=10_000_000L)
                            assertTrue(rows[4][3]-rows[4][2]>=30_000_000L)
                            assertEquals(123L,rows[2][10]);assertEquals(0L,rows[2][9])
                            for((i,row) in rows.withIndex()) {
                                assertEquals((i+1).toLong(),row[1]);assertTrue(row[7]>=row[3])
                                if(i>0) assertEquals(rows[i-1][7],row[2])
                                if(row[18]!=2L) { assertEquals(-1L,row[9]);assertEquals(-1L,row[10]) }
                            }
                            sink.close();assertTrue(sink.awaitSeal(2000))
                        }
                    }
                }
            }
        } } finally { code.fill(0);pool.shutdownNow() }
    }
    private fun row(id: Long) = LongArray(19).apply { this[0]=1;this[1]=id;this[18]=3 }
    @Test fun boundedJournalCapSealAndFailure() {
        val out=StringWriter();val j=AudioReceiveSpsc(output={out},capacity=2)
        assertTrue(j.beginAttempt(1));assertTrue(j.endAttempt(row(1)))
        assertFalse(j.beginAttempt(2));j.close();assertTrue(j.awaitSeal(2000))
        assertTrue(j.capped);assertEquals(1L,j.loss.get())
        val failed=AudioReceiveSpsc(output={throw java.io.IOException()})
        assertFalse(failed.awaitSeal(2000));assertTrue(failed.writerError);assertFalse(failed.active)
    }
    @Test fun durationStopsObserverOnlyAndRejectsLate() {
        val now=java.util.concurrent.atomic.AtomicLong(1);val out=StringWriter()
        val j=AudioReceiveSpsc(output={out},durationNs=60,clock=now::get)
        assertTrue(j.beginAttempt(1));now.set(61);assertFalse(j.active)
        assertFalse(j.beginAttempt(2));assertTrue(j.endAttempt(row(1).apply { this[18]=2 }))
        assertTrue(j.handoff(row(1).apply { this[0]=2 }))
        assertTrue(j.awaitSeal(2000));assertEquals(0L,j.late.get())
        assertTrue(out.toString().contains("#footer,2,0,0,0,0,"))
    }
    @Test fun overdueInflightExplicitInvalidNoPostSealWrites() {
        val out=StringWriter();val j=AudioReceiveSpsc(output={out},graceNs=1_000_000)
        assertTrue(j.beginAttempt(1));j.close();assertTrue(j.awaitSeal(2000))
        val sealed=out.toString();val f=sealed.lineSequence().first { it.startsWith("#footer") }.split(',')
        assertEquals("1",f[10]);assertEquals("1",f[11])
        assertFalse(j.endAttempt(row(1)));assertFalse(j.beginAttempt(2));assertEquals(sealed,out.toString())
    }
    @Test fun completeWithoutHandoffIsExplicitIncomplete() {
        val out=StringWriter();val j=AudioReceiveSpsc(output={out},graceNs=1_000_000)
        assertTrue(j.beginAttempt(1));assertTrue(j.endAttempt(row(1).apply { this[18]=2 }))
        j.close();assertTrue(j.awaitSeal(2000))
        val footer=out.toString().lineSequence().first { it.startsWith("#footer") }.split(',')
        assertEquals("1",footer[10]);assertEquals("1",footer[11])
        assertFalse(j.handoff(row(1).apply { this[0]=2 }))
    }
    @Test fun concurrentCloseAndPublicationFence() {
        repeat(30) {
            val out=StringWriter();val j=AudioReceiveSpsc(output={out})
            assertTrue(j.beginAttempt(1));val t=Thread { j.close() };t.start()
            assertTrue(j.endAttempt(row(1)));t.join();assertTrue(j.awaitSeal(2000))
            assertTrue(out.toString().contains("#footer,1,0,0,0,0,"))
        }
    }
}
