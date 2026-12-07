package dev.tvlink.phone

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Semaphore
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger

class NativeSourceEncodedEvidenceTest {
    private val start = 1_000_000_000_000L
    private val boundary = longArrayOf(2, 0, start-2_000_000, start-1_000_000, start+1_800_000_000_000L-2_000_000L, start-500_000)
    private val capture = "run-12345678-1234-1234-1234-123456789abc"
    private fun root() = Files.createTempDirectory("source-encoded-unit-").toFile()
    private class Clock(@Volatile var ns: Long) {
        val permit = CountDownLatch(1)
        val configDrained = CountDownLatch(1)
        private val writerCalls = AtomicInteger()
        fun now(): Long {
            if (Thread.currentThread().name == "tvlink-source-encoded") {
                check(permit.await(5,TimeUnit.SECONDS))
                if (writerCalls.incrementAndGet() == 2) configDrained.countDown()
            }
            return ns
        }
    }
    private fun evidence(root: File, clock: Clock, limits: NativeSourceEncodedEvidence.Limits = NativeSourceEncodedEvidence.Limits(),
                         open: (() -> OutputStream)? = null) =
        NativeSourceEncodedEvidence(root, 7, capture, start, boundary, limits, clock::now, open)
    private fun config(e: NativeSourceEncodedEvidence) = e.csd(byteArrayOf(0,0,0,1,0x67),byteArrayOf(0,0,0,1,0x68))
    private fun frame(e: NativeSourceEncodedEvidence, id: Long = 1, size: Int = 10, at: Long = start+id*1_000_000) =
        e.frame(id, (start+id*500_000)/1000, 1, 1, at, ByteArray(size))
    private fun finish(e: NativeSourceEncodedEvidence, c: Clock): String {
        c.ns = start+60_000_000_000L; e.close(); c.permit.countDown(); assertTrue(e.awaitClosed(2000))
        return File(e.directory,"footer.json").readText()
    }

    @Test fun `qualification excludes all non owned unbound or stale inputs BitsUT`() {
        val component = DebugSourcePolicy.COMPONENT
        assertTrue(NativeSourceEncodedEvidence.qualified(true,true,component,true,true))
        assertFalse(NativeSourceEncodedEvidence.qualified(false,true,component,true,true))
        assertFalse(NativeSourceEncodedEvidence.qualified(true,false,component,true,true))
        assertFalse(NativeSourceEncodedEvidence.qualified(true,true,component+"Alias",true,true))
        assertFalse(NativeSourceEncodedEvidence.qualified(true,true,component,false,true))
        assertFalse(NativeSourceEncodedEvidence.qualified(true,true,component,true,false))
    }
    @Test fun `unique originals close with truthful counters and immutable boundary BitsUT`() {
        val r=root(); val c=Clock(start)
        val b=boundary.copyOf(); val a=NativeSourceEncodedEvidence(r,7,capture,start,b,clock=c::now)
        b.fill(0)
        val second=evidence(r,c)
        try {
            assertNotEquals(a.directory,second.directory)
            assertTrue(config(a)); assertTrue(frame(a)); assertTrue(frame(a,2,30))
            val footer=finish(a,c)
            assertTrue(footer.contains("\"count\":2")); assertTrue(footer.contains("\"bytes\":40"))
            assertTrue(footer.contains("\"loss\":0")); assertTrue(footer.contains("\"closed\":true"))
            assertTrue(File(a.directory,"encoded.v1.bin").length()>40)
            assertFalse(frame(a,3)); a.close()
        } finally { a.close();second.close();c.permit.countDown();assertTrue(second.awaitClosed(2000));r.deleteRecursively() }
    }
    @Test fun `queue byte and entry limits include retained inflight BitsUT`() {
        for (limits in listOf(NativeSourceEncodedEvidence.Limits(queueBytes=16400,entries=32),
                              NativeSourceEncodedEvidence.Limits(queueBytes=100000,entries=1))) {
            val r=root(); val c=Clock(start); val blocked=CountDownLatch(1);val release=CountDownLatch(1)
            val sink=object: OutputStream() {
                override fun write(value: Int) { blocked.countDown(); check(release.await(2,TimeUnit.SECONDS)) }
                override fun write(b: ByteArray,off: Int,len: Int) { write(0) }
            }
            val e=evidence(r,c,limits) { sink }
            try {
                assertTrue(config(e)); c.permit.countDown()
                assertTrue(c.configDrained.await(2,TimeUnit.SECONDS))
                assertTrue(frame(e,size=16000)); assertTrue(blocked.await(2,TimeUnit.SECONDS))
                assertFalse(frame(e,2,1000)) // dequeued AU remains reserved until disk completes
                e.close() // must return while writer is blocked
                release.countDown()
                val footer=finish(e,c)
                assertTrue(footer.contains("\"loss\":1"))
                assertTrue(footer.contains("\"peak_queue_entries\":1"))
            } finally { release.countDown();e.close();c.permit.countDown();e.awaitClosed(2000);r.deleteRecursively() }
        }
    }
    @Test fun `dynamic AU and total file cap fail diagnostic only BitsUT`() {
        for (limits in listOf(NativeSourceEncodedEvidence.Limits(accessUnits=1),
                              NativeSourceEncodedEvidence.Limits(fileBytes=1150))) {
            val r=root();val c=Clock(start);val e=evidence(r,c,limits)
            try {
                assertTrue(config(e)); assertTrue(frame(e))
                assertFalse(frame(e,2,100))
                assertTrue(finish(e,c).contains("\"loss\":1"))
            } finally { e.close();c.permit.countDown();e.awaitClosed(2000);r.deleteRecursively() }
        }
    }
    @Test fun `window exclusion differs from invalid timestamp loss BitsUT`() {
        val r=root();val c=Clock(start);val e=evidence(r,c)
        try {
            assertTrue(config(e))
            assertFalse(frame(e,at=start-1))
            assertFalse(frame(e,at=start+60_000_000_000L)) // excluded endpoint is not loss
            assertTrue(frame(e))
            assertFalse(e.frame(2,Long.MAX_VALUE,1,1,start+2_000_000,byteArrayOf(1)))
            assertFalse(e.frame(2,start/1000,1,1,start+2_000_000,byteArrayOf(1)))
            assertTrue(finish(e,c).contains("\"loss\":3"))
        } finally {e.close();c.permit.countDown();e.awaitClosed(2000);r.deleteRecursively()}
    }
    @Test fun `missing duplicate CSD and reversed ids never valid BitsUT`() {
        val r=root();val c=Clock(start);val e=evidence(r,c)
        try {
            assertFalse(frame(e));assertTrue(config(e));assertFalse(config(e))
            assertTrue(frame(e));assertFalse(frame(e))
            assertTrue(finish(e,c).contains("\"loss\":3"))
        } finally {e.close();c.permit.countDown();e.awaitClosed(2000);r.deleteRecursively()}
    }
    @Test fun `write failure closes writer and cannot produce valid footer BitsUT`() {
        val r=root();val c=Clock(start);val e=evidence(r,c) { object: OutputStream() {
            override fun write(value: Int) { throw IOException("test injected storage failure") }
        } }
        try {
            config(e); frame(e)
            val footer=finish(e,c)
            assertTrue(footer.contains("\"write_failure\":true"))
            assertTrue(footer.contains("\"closed\":false"))
        } finally {e.close();c.permit.countDown();e.awaitClosed(2000);r.deleteRecursively()}
    }
    @Test fun `extra producer fails diagnostic and cannot modify accepted state BitsUT`() {
        val r=root();val c=Clock(start);val e=evidence(r,c)
        try {
            assertTrue(config(e))
            val result=CompletableFuture<Boolean>()
            val other=Thread { result.complete(frame(e)) }.apply { start() }
            assertFalse(result.get(1,TimeUnit.SECONDS));other.join(1000)
            assertFalse(frame(e,2)) // ownership violation latches diagnostic failure
            val footer=finish(e,c)
            assertTrue(footer.contains("\"loss\":2"))
            assertTrue(footer.contains("\"accepted_count\":0"))
        } finally {e.close();c.permit.countDown();e.awaitClosed(2000);r.deleteRecursively()}
    }

    @Test fun `default 32 entries and autonomous window close are exact BitsUT`() {
        val r=root();val c=Clock(start);val e=evidence(r,c)
        try {
            assertTrue(config(e))
            for (i in 1L..31L) assertTrue(frame(e,i))
            assertFalse(frame(e,32))
            c.ns=start+60_000_000_000L;c.permit.countDown()
            assertTrue(e.awaitClosed(2000))
            val footer=File(e.directory,"footer.json").readText()
            assertTrue(footer.contains("\"peak_queue_entries\":32"))
            assertTrue(footer.contains("\"loss\":1"))
            assertTrue(footer.contains("\"count\":31"))
        } finally {e.close();c.permit.countDown();e.awaitClosed(2000);r.deleteRecursively()}
    }
    private fun binary(stream: ByteArray): Pair<List<Long>, List<Long>> {
        val input=DataInputStream(ByteArrayInputStream(stream))
        val magic=ByteArray(8);input.readFully(magic);assertEquals("TVLSE001",String(magic))
        assertEquals(1,input.readInt());assertEquals(7,input.readLong())
        assertEquals(start,input.readLong());assertEquals(start+60_000_000_000L,input.readLong())
        assertEquals(1920,input.readInt());assertEquals(1080,input.readInt())
        boundary.forEach { assertEquals(it,input.readLong()) }
        assertEquals(capture,input.readUTF());assertTrue(input.readUTF().matches(Regex("[a-f0-9-]{36}")))
        assertEquals("phone_System.nanoTime_ns_PTS_us",input.readUTF())
        assertEquals(DebugSourcePolicy.COMPONENT,input.readUTF())
        assertEquals(1,input.readInt())
        repeat(2) { val bytes=ByteArray(input.readInt());input.readFully(bytes);assertEquals(5,bytes.size) }
        val ids=mutableListOf<Long>()
        while (true) {
            val kind=input.readInt();if (kind==-1) break
            assertEquals(2,kind);val id=input.readLong();ids.add(id)
            assertEquals((start+id*500_000)/1000,input.readLong())
            assertEquals(1,input.readInt());assertEquals(1,input.readInt())
            assertEquals(start+id*1_000_000,input.readLong())
            val payload=ByteArray(input.readInt());input.readFully(payload)
            assertTrue(payload.all { it==0.toByte() })
        }
        val counters=List(6) { input.readLong() }
        assertFalse(input.readBoolean());assertTrue(input.readBoolean())
        assertTrue(input.readInt() in 1..2*1024*1024);assertTrue(input.readInt() in 1..32)
        assertEquals(-1,input.read());return ids to counters
    }

    @Test fun `three thousands of real offers with concurrent writer retain every field BitsUT`() {
        repeat(3) {
            val r=root();val c=Clock(start);val permits=Semaphore(14);val bytes=ByteArrayOutputStream()
            val sink=object: OutputStream() {
                override fun write(value: Int) { bytes.write(value) }
                override fun write(b: ByteArray,off: Int,len: Int) {
                    bytes.write(b,off,len)
                    if (len==16000) permits.release() // test pacing outside offer; no retry on rejection
                }
            }
            val e=evidence(r,c,open={sink});val producerResult=CompletableFuture<Unit>()
            val owner=Thread {
                try {
                    assertTrue(config(e));c.permit.countDown()
                    for (id in 1L..2048L) {
                        assertTrue(permits.tryAcquire(2,TimeUnit.SECONDS))
                        assertTrue("rejected AU $id",frame(e,id,16000))
                    }
                    producerResult.complete(Unit)
                } catch (t:Throwable) { producerResult.completeExceptionally(t) }
            }
            try {
                owner.start();producerResult.get(15,TimeUnit.SECONDS);owner.join(1000)
                val footer=finish(e,c);val (ids,counters)=binary(bytes.toByteArray())
                assertEquals((1L..2048L).toList(),ids)
                assertEquals(listOf(start+60_000_000_000L,2048L,2048L*16000,2048L,2048L*16000,0L),counters)
                assertTrue(footer.contains("\"loss\":0"));assertTrue(footer.contains("\"count\":2048"))
            } finally {e.close();c.permit.countDown();e.awaitClosed(2000);owner.join(1000);r.deleteRecursively()}
        }
    }

    @Test fun `blocked writer never makes producer wait and inflight retains default entry cap BitsUT`() {
        val r=root();val c=Clock(start);val blocked=CountDownLatch(1);val release=CountDownLatch(1)
        val offered=CompletableFuture<Unit>();val go=CountDownLatch(1)
        val sink=object: OutputStream() {
            override fun write(value: Int) { blocked.countDown();check(release.await(5,TimeUnit.SECONDS)) }
            override fun write(b:ByteArray,off:Int,len:Int) { write(0) }
        }
        val e=evidence(r,c,open={sink})
        val owner=Thread {
            try {
                assertTrue(config(e));c.permit.countDown();assertTrue(c.configDrained.await(2,TimeUnit.SECONDS))
                assertTrue(frame(e,size=16000));assertTrue(go.await(2,TimeUnit.SECONDS))
                for (id in 2L..32L) assertTrue(frame(e,id))
                assertFalse(frame(e,33));e.close();offered.complete(Unit)
            } catch (t:Throwable) {offered.completeExceptionally(t)}
        }
        try {
            owner.start();assertTrue(blocked.await(2,TimeUnit.SECONDS));go.countDown()
            offered.get(1,TimeUnit.SECONDS) // IO is still blocked, including close()
            release.countDown();val footer=finish(e,c);owner.join(1000)
            assertTrue(footer.contains("\"count\":32"));assertTrue(footer.contains("\"loss\":1"))
            assertTrue(footer.contains("\"peak_queue_entries\":32"))
        } finally {go.countDown();release.countDown();e.close();c.permit.countDown();e.awaitClosed(2000);owner.join(1000);r.deleteRecursively()}
    }

    @Test fun `close races real producer offers with matching final counters BitsUT`() {
        repeat(100) {
            val r=root();val c=Clock(start);val out=ByteArrayOutputStream();val go=CountDownLatch(1)
            val ready=CountDownLatch(1);val result=CompletableFuture<Long>()
            val e=evidence(r,c,open={out})
            val owner=Thread {
                try {
                    assertTrue(config(e));assertTrue(frame(e));c.permit.countDown()
                    ready.countDown();check(go.await(2,TimeUnit.SECONDS))
                    var accepted=1L
                    for (id in 2L..16L) if (frame(e,id)) accepted++
                    result.complete(accepted)
                } catch (t:Throwable) {result.completeExceptionally(t)}
            }
            try {
                owner.start();assertTrue(ready.await(2,TimeUnit.SECONDS))
                go.countDown();c.ns=start+60_000_000_000L;e.close()
                val accepted=result.get(2,TimeUnit.SECONDS);assertTrue(accepted>=1L)
                assertTrue(e.awaitClosed(2000));owner.join(1000)
                val (ids,counters)=binary(out.toByteArray())
                assertEquals(accepted,ids.size.toLong());assertEquals(accepted,counters[1]);assertEquals(accepted,counters[3])
                assertEquals(0L,counters[5]);assertEquals(counters[2],counters[4])
                val footer=File(e.directory,"footer.json").readText()
                assertTrue(footer.contains("\"accepted_count\":$accepted"));assertTrue(footer.contains("\"loss\":0"))
                val saved=footer;assertFalse(frame(e,20));assertEquals(saved,File(e.directory,"footer.json").readText())
            } finally {go.countDown();e.close();c.permit.countDown();e.awaitClosed(2000);owner.join(1000);r.deleteRecursively()}
        }
    }

    @Test fun `stream close and constructor open failures remain invalid BitsUT`() {
        for (openFailure in listOf(true,false)) {
            val r=root();val c=Clock(start)
            val e=evidence(r,c,open={
                if (openFailure) throw IOException("open failure")
                object: ByteArrayOutputStream() { override fun close() {throw IOException("close failure")} }
            })
            try {
                config(e);frame(e);val footer=finish(e,c)
                assertTrue(footer.contains("\"write_failure\":true"));assertTrue(footer.contains("\"closed\":false"))
            } finally {e.close();c.permit.countDown();e.awaitClosed(2000);r.deleteRecursively()}
        }
    }

    @Test fun `invalid AU fields and exact byte budget preserve diagnostic loss BitsUT`() {
        val r=root();val c=Clock(start);val e=evidence(r,c)
        try {
            assertFalse(e.csd(ByteArray(4097),byteArrayOf(1)))
            assertFalse(e.csd(byteArrayOf(1),byteArrayOf()))
            assertTrue(config(e));assertTrue(frame(e))
            for (bad in listOf<()->Boolean>(
                {e.frame(2,(start+1_000_000)/1000,2,1,start+2_000_000,byteArrayOf(1))},
                {e.frame(2,(start+1_000_000)/1000,1,0,start+2_000_000,byteArrayOf(1))},
                {e.frame(2,(start+1_000_000)/1000,1,3,start+2_000_000,byteArrayOf(1))},
                {e.frame(2,(start+1_000_000)/1000,1,1,start+2_000_000,byteArrayOf())},
                {e.frame(0,(start+1_000_000)/1000,1,1,start+2_000_000,byteArrayOf(1))},
                {e.frame(2,0,1,1,start+2_000_000,byteArrayOf(1))},
                {e.frame(2,(start+2_000_000)/1000,1,1,start+1_000_000,byteArrayOf(1))},
                {e.frame(2,(start+1_000_000)/1000,1,1,start+500_000,byteArrayOf(1))}
            )) assertFalse(bad())
            assertTrue(frame(e,2));val footer=finish(e,c)
            assertTrue(footer.contains("\"loss\":10"));assertTrue(footer.contains("\"count\":2"))
        } finally {e.close();c.permit.countDown();e.awaitClosed(2000);r.deleteRecursively()}
        val r2=root();val c2=Clock(start);val e2=evidence(r2,c2)
        try {
            assertTrue(config(e2));assertTrue(frame(e2,size=2*1024*1024-62))
            assertFalse(frame(e2,2,1));val footer=finish(e2,c2)
            assertTrue(footer.contains("\"peak_queue_bytes\":2097152"))
            assertTrue(footer.contains("\"loss\":1"))
        } finally {e2.close();c2.permit.countDown();e2.awaitClosed(2000);r2.deleteRecursively()}
    }

    @Test fun `constructor rejects expanded limits and invalid binding BitsUT`() {
        for (build in listOf<()->Any>({NativeSourceEncodedEvidence.Limits(entries=33)},
            {NativeSourceEncodedEvidence.Limits(queueBytes=2*1024*1024+1)},
            {NativeSourceEncodedEvidence.Limits(windowNs=60_000_000_001)},
            {NativeSourceEncodedEvidence.Limits(accessUnits=8193)},
            {NativeSourceEncodedEvidence.Limits(fileBytes=96L*1024*1024+1)})) {
            try {build();fail("expanded bound")} catch (_:IllegalArgumentException) { }
        }
        val r=root()
        try {
            for (build in listOf<()->Any>(
                {NativeSourceEncodedEvidence(r,7,capture,start,longArrayOf())},
                {NativeSourceEncodedEvidence(r,0,capture,start,boundary)},
                {NativeSourceEncodedEvidence(r,7,"not-a-run",start,boundary)},
                {NativeSourceEncodedEvidence(r,7,capture,start-1_000_000,boundary)},
                {NativeSourceEncodedEvidence(r,7,capture,start,boundary.copyOf().apply {this[4]=start+10_000_000})}
            )) {
                try {build();fail("invalid constructor")} catch (_:IllegalArgumentException) { }
            }
        } finally {r.deleteRecursively()}
    }

    // 第一次类型检查与 mkdirs 之间插入真实文件系统动作，固定竞态顺序。
    private class ParentCreationFixture(path: File, private val competitor: (File) -> Unit) : File(path.path) {
        val calls = mutableListOf<String>()
        override fun isDirectory(): Boolean {
            val result = super.isDirectory()
            calls += "isDirectory=$result"
            return result
        }
        override fun mkdirs(): Boolean {
            calls += "competitor"
            competitor(File(path))
            val result = super.mkdirs()
            calls += "mkdirs=$result"
            return result
        }
    }

    @Test fun `parent created by competing writer after first check remains usable BitsUT`() {
        val r = root()
        val parent = ParentCreationFixture(File(r, "source-encoded")) { assertTrue(it.mkdirs()) }
        try {
            NativeSourceEncodedEvidence.ensureParentDirectory(parent)
            assertEquals(listOf("isDirectory=false", "competitor", "mkdirs=false", "isDirectory=true"), parent.calls)
            // CREATE_NEW 仍为独占写入，成功共享的仅为父目录。
            val original = File(parent, "original.bin").toPath()
            Files.write(original, byteArrayOf(7), java.nio.file.StandardOpenOption.CREATE_NEW)
            assertThrows(java.nio.file.FileAlreadyExistsException::class.java) {
                Files.write(original, byteArrayOf(8), java.nio.file.StandardOpenOption.CREATE_NEW)
            }
            assertArrayEquals(byteArrayOf(7), Files.readAllBytes(original))
        } finally { r.deleteRecursively() }
    }

    @Test fun `existing and newly created parents remain usable BitsUT`() {
        val r = root()
        try {
            NativeSourceEncodedEvidence.ensureParentDirectory(r)
            val fresh = File(r, "new/nested/source-encoded")
            NativeSourceEncodedEvidence.ensureParentDirectory(fresh)
            assertTrue(fresh.isDirectory)
            File(fresh, "sentinel").writeText("preserve")
            NativeSourceEncodedEvidence.ensureParentDirectory(fresh)
            assertEquals("preserve", File(fresh, "sentinel").readText())
        } finally { r.deleteRecursively() }
    }

    @Test fun `regular file created between parent check and mkdirs remains rejected BitsUT`() {
        val r = root()
        val parent = ParentCreationFixture(File(r, "source-encoded")) { it.writeText("other owner") }
        try {
            assertThrows(IllegalStateException::class.java) { NativeSourceEncodedEvidence.ensureParentDirectory(parent) }
            assertEquals(listOf("isDirectory=false", "competitor", "mkdirs=false", "isDirectory=false"), parent.calls)
            assertEquals("other owner", parent.readText())
        } finally { r.deleteRecursively() }
    }

    @Test fun `failed parent creation without directory remains rejected BitsUT`() {
        val r = root()
        val parent = object : File(r, "source-encoded") {
            override fun mkdirs() = false // 确定性表示存储拒绝，路径仍不存在。
        }
        try {
            assertThrows(IllegalStateException::class.java) { NativeSourceEncodedEvidence.ensureParentDirectory(parent) }
            assertFalse(parent.exists())
        } finally { r.deleteRecursively() }
    }

    @Test fun `parent security failure is not swallowed BitsUT`() {
        val r = root()
        val denied = SecurityException("storage denied")
        val parent = object : File(r, "source-encoded") {
            override fun mkdirs(): Boolean = throw denied
        }
        try {
            assertSame(denied, assertThrows(SecurityException::class.java) {
                NativeSourceEncodedEvidence.ensureParentDirectory(parent)
            })
            assertFalse(parent.exists())
        } finally { r.deleteRecursively() }
    }

    @Test fun `two unique originals sharing parent retain separate exact counters BitsUT`() {
        val r = root(); val c = Clock(start)
        val first = evidence(r, c); val second = evidence(r, c)
        try {
            assertTrue(config(first)); assertTrue(frame(first)); assertTrue(frame(first, 2, 30))
            assertTrue(config(second)); assertTrue(frame(second, 1, 15))
            val a = finish(first, c); val b = finish(second, c)
            assertNotEquals(first.directory, second.directory)
            assertEquals(first.directory.parentFile, second.directory.parentFile)
            for (footer in listOf(a, b)) {
                assertTrue(footer.contains("\"loss\":0"))
                assertTrue(footer.contains("\"write_failure\":false"))
                assertTrue(footer.contains("\"closed\":true"))
            }
            assertTrue(a.contains("\"count\":2")); assertTrue(a.contains("\"accepted_count\":2"))
            assertTrue(a.contains("\"bytes\":40")); assertTrue(a.contains("\"accepted_bytes\":40"))
            assertTrue(b.contains("\"count\":1")); assertTrue(b.contains("\"accepted_count\":1"))
            assertTrue(b.contains("\"bytes\":15")); assertTrue(b.contains("\"accepted_bytes\":15"))
            val (firstIds, firstCounters) = binary(File(first.directory, "encoded.v1.bin").readBytes())
            val (secondIds, secondCounters) = binary(File(second.directory, "encoded.v1.bin").readBytes())
            assertEquals(listOf(1L, 2L), firstIds); assertEquals(listOf(1L), secondIds)
            assertEquals(listOf(start+60_000_000_000L, 2L, 40L, 2L, 40L, 0L), firstCounters)
            assertEquals(listOf(start+60_000_000_000L, 1L, 15L, 1L, 15L, 0L), secondCounters)
            assertEquals(setOf(first.directory.name, second.directory.name), first.directory.parentFile!!.list()!!.toSet())
        } finally { first.close(); second.close(); c.permit.countDown(); first.awaitClosed(2000); second.awaitClosed(2000); r.deleteRecursively() }
    }

    @Test fun `file parent and blocked ancestor close without invented footer BitsUT`() {
        for (blockedAncestor in listOf(false, true)) {
            val r = root(); val c = Clock(start)
            val sentinel = File(r, if (blockedAncestor) "files" else "source-encoded")
            sentinel.writeText("other owner")
            val files = if (blockedAncestor) sentinel else r
            val opened = AtomicInteger()
            val e = evidence(files, c, open = { opened.incrementAndGet(); ByteArrayOutputStream() })
            try {
                e.close(); c.permit.countDown(); assertTrue(e.awaitClosed(2000))
                assertFalse(config(e)); assertFalse(frame(e))
                assertEquals(0, opened.get())
                assertFalse(e.directory.exists()); assertFalse(File(e.directory, "footer.json").exists())
                assertEquals("other owner", sentinel.readText())
                assertEquals(listOf(sentinel.name), r.list()!!.toList())
            } finally { e.close(); c.permit.countDown(); e.awaitClosed(2000); r.deleteRecursively() }
        }
    }

    @Test fun `nonwritable shared parent cannot create original or valid footer BitsUT`() {
        val r = root(); val c = Clock(start); val parent = File(r, "source-encoded")
        assertTrue(parent.mkdir())
        val sentinel = File(parent, "sentinel").apply { writeText("other owner") }
        val permissions = Files.getPosixFilePermissions(parent.toPath())
        var e: NativeSourceEncodedEvidence? = null
        try {
            Files.setPosixFilePermissions(parent.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("r-x------"))
            assertFalse("fixture requires a nonwritable parent", Files.isWritable(parent.toPath()))
            val opened = AtomicInteger()
            val writer = evidence(r, c, open = { opened.incrementAndGet(); ByteArrayOutputStream() })
            e = writer
            writer.close(); c.permit.countDown(); assertTrue(writer.awaitClosed(2000))
            assertEquals(0, opened.get()); assertFalse(config(writer)); assertFalse(frame(writer))
            assertFalse(writer.directory.exists()); assertFalse(File(writer.directory, "footer.json").exists())
            assertEquals("other owner", sentinel.readText()); assertEquals(listOf("sentinel"), parent.list()!!.toList())
        } finally {
            e?.close(); c.permit.countDown(); e?.awaitClosed(2000)
            Files.setPosixFilePermissions(parent.toPath(), permissions); r.deleteRecursively()
        }
    }
}
