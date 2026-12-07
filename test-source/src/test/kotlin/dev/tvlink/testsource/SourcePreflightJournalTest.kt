package dev.tvlink.testsource

import dev.tvlink.timing.NumericJournal
import java.io.DataOutputStream
import java.io.DataInputStream
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SourcePreflightJournalTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun rows(file: File): List<List<Long>> = DataInputStream(file.inputStream()).use { input ->
        val words = ArrayList<Long>()
        while (input.available() > 0) words.add(input.readLong())
        assertEquals(0, (words.size - 4) % 8)
        assertEquals(listOf(0x54564c4a4e4c3031L, 1L), words.take(2))
        words.drop(4).chunked(8)
    }
    private fun journal(stream: Long, file: File) = NumericJournal(stream, 1024, onFailure = { throw AssertionError(it) }) {
        check(file.createNewFile()); file.outputStream()
    }

    @Test fun `failed preparation preserves every actual post gap and terminal without formal denominator BitsUT`() {
        val run = SourceRunStore.create(temporary.root)
        val file = File(run.directory, "preflight.v1.bin")
        val trace = journal(20, file)
        val deadline = 1_000_000_000L
        assertTrue(trace.record(1, 0, run.number, deadline, SourcePreflight.PREPARATION_NS))
        assertTrue(trace.record(2, 100, 108_000, 1, 2, 99, -1, 99))
        assertTrue(trace.record(2, 268_377_100, 108_001, 268_377_000, 268_377_001, 268_377_099, 268_377_000, 100))
        // This real post straddled the fixed deadline: retain it and its failure, never crop it away.
        assertTrue(trace.record(2, deadline + 1, 108_002, deadline - 2, deadline - 1, deadline, 731_622_901, 3))
        assertTrue(trace.record(5, deadline + 2, 108_002, deadline - 2))
        assertTrue(trace.record(4, deadline + 3, run.number, deadline, 4, 2, 3, deadline + 1))
        trace.finish(deadline + 3); assertTrue(trace.awaitWriter(2000))
        val recorded = rows(file)
        assertEquals(listOf(1L, 2L, 2L, 2L, 5L, 4L, -1L), recorded.map { it[0] })
        assertEquals(268_377_000L, recorded[2][6])
        assertEquals(deadline + 1, recorded[3][1])
        assertEquals(6L, recorded.last()[2])
        assertEquals(listOf(0L, 0L, 0L, 0L, 0L), recorded.last().drop(3))
        assertFalse(File(run.directory, "source.v1.bin").exists())
        val original = file.readBytes()
        SourceRunStore.create(temporary.root)
        assertArrayEquals(original, file.readBytes())
    }

    @Test fun `preparation and unchanged source stream2 preserve separate identities and real origin BitsUT`() {
        val run = SourceRunStore.create(temporary.root)
        val prepFile = File(run.directory, "preflight.v1.bin")
        val sourceFile = File(run.directory, "source.v1.bin")
        val prep = journal(20, prepFile)
        val formal = journal(2, sourceFile)
        val post = 1_017_366_666L
        val vsync = 1_016_666_666L
        val end = SourceCadence(vsync).endNs
        assertTrue(prep.record(1, 0, run.number, SourcePreflight.PREPARATION_NS))
        assertTrue(prep.record(2, 999_000_000, 108_059, 998_000_000))
        assertTrue(prep.record(9, post, run.number, vsync, vsync, end, 60))
        assertTrue(formal.record(1, vsync, run.number, end, 1, 1920, 1080, 60))
        assertTrue(formal.record(2, post, 0, vsync, vsync + 1, post - 1, 1920, 1080))
        prep.finish(post); formal.finish(post)
        assertTrue(prep.awaitWriter(2000)); assertTrue(formal.awaitWriter(2000))
        DataInputStream(prepFile.inputStream()).use { it.readLong(); it.readLong(); assertEquals(20L, it.readLong()) }
        DataInputStream(sourceFile.inputStream()).use { it.readLong(); it.readLong(); assertEquals(2L, it.readLong()) }
        val source = rows(sourceFile)
        assertEquals(listOf(1L, vsync, run.number, vsync + 1_800_000_000_000L, 1L, 1920L, 1080L, 60L), source.first())
        assertEquals(listOf(2L, post, 0L, vsync, vsync + 1, post - 1, 1920L, 1080L), source[1])
        assertEquals(listOf(1L, 2L, 9L, -1L), rows(prepFile).map { it[0] })
        assertEquals(2L, source.last()[2])
        assertEquals(listOf(0L, 0L, 0L, 0L, 0L), source.last().drop(3))
    }
    @Test fun `committed source journal exports real callback clocks for legacy analyzers BitsUT`() {
        val root = System.getenv("TVLINK_CLOCK_FIXTURE_ROOT")?.let { File(it) } ?: temporary.root
        assertTrue(root.mkdirs() || root.isDirectory)
        val attempt = SourceRunStore.create(root)
        val owner = attempt.number
        val state = SourcePreflight()
        val start = 2_000_000_000L
        assertTrue(state.start(owner, start, true))
        val prepFile = File(attempt.directory, "preflight.v1.bin")
        val prep = journal(20, prepFile)
        assertTrue(prep.record(1, start, owner, state.deadlineNs, SourcePreflight.PREPARATION_NS))
        // 每次准备 post 都独立留存；固定 deadline 不从最后 post 重置。
        for (i in 1L..59L) {
            val v = start + i * SourceCadence.SECOND_NS / 60
            assertEquals(SourcePreflight.Action.PREPARE, state.frame(owner, v, v + 1, true))
            assertTrue(state.preparedPost(v, v + 700_000, true))
            assertTrue(prep.record(2, v + 700_000, 108_000 + i - 1, v, v + 1, v + 600_000))
        }
        assertEquals(SourcePreflight.Action.NONE, state.frame(owner, state.deadlineNs, state.deadlineNs, true))
        val vsync = state.deadlineNs + 16_666_666
        val post = vsync + 700_000
        assertEquals(SourcePreflight.Action.FIRST_FORMAL, state.frame(owner, vsync, vsync + 1, true))
        assertEquals(-1L, state.originNs)
        assertTrue(state.beginFormal(owner, vsync, post, true))
        assertEquals(vsync, state.originNs)
        val clock = SourceCadence(state.originNs)
        val sourceFile = File(attempt.directory, "source.v1.bin")
        // 离线一次性写入 3605 条，测试专用容量容纳批量 fixture；生产容量保持原值。
        val source = NumericJournal(2, 112_000, capacity = 4096, onFailure = { throw AssertionError(it) }) {
            check(sourceFile.createNewFile()); sourceFile.outputStream()
        }
        val count = SourcePosts()
        assertTrue(source.record(1, clock.originNs, owner, clock.endNs, 1, 1920, 1080, 60))
        var lastPost = post
        for (i in 0L..3604L) {
            val v = vsync + i * SourceCadence.SECOND_NS / 60
            val actualPost = v + 700_000
            assertEquals(i, clock.next(v))
            assertTrue(count.accept(i, true, 1920, 1080, true))
            assertTrue(source.record(2, actualPost, i, v, v + 1, v + 600_000, 1920, 1080))
            lastPost = actualPost
        }
        assertTrue(source.record(4, lastPost + 1, owner, clock.endNs, 2, count.valid, -1))
        assertTrue(prep.record(9, post, owner, vsync, clock.originNs, clock.endNs, state.preparedPosts))
        prep.finish(post); source.finish(lastPost + 2)
        assertTrue(prep.awaitWriter(2000)); assertTrue(source.awaitWriter(2000))
        val recorded = rows(sourceFile)
        assertEquals(vsync, recorded[0][1])
        assertEquals(vsync, recorded[1][3])
        assertEquals(post, recorded[1][1])
        assertEquals(700_000L, recorded[1][1] - recorded[1][3])
        assertEquals(vsync + 1_800_000_000_000L, recorded[0][3])
        assertEquals(59L, state.preparedPosts)
        assertEquals(3605L, count.valid)
        DataOutputStream(File(attempt.directory, "callback.v2.bin").outputStream()).use {
            // 与真实 callback 相同的 slot/vsync/post/end；receipt 由接收门实传。
            listOf(0L, vsync, post, clock.endNs, post + 200_000).forEach(it::writeLong)
        }
        val original = prepFile.readBytes()
        SourceRunStore.create(root)
        assertArrayEquals(original, prepFile.readBytes())
        if (System.getenv("TVLINK_CLOCK_FIXTURE_ROOT") != null) {
            File(root, "latest.txt").writeText(attempt.directory.absolutePath)
        }
    }

}
