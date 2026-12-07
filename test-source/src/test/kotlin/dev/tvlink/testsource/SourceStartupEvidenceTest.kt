package dev.tvlink.testsource

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SourceStartupEvidenceTest {
    @get:Rule val temporary = TemporaryFolder()
    private val id = "12345678-1234-1234-1234-123456789abc"
    private val snapshot = SourceStartupEvidence.Snapshot(7, 8, -1, -2, 4, 10001, 1, 1)
    private fun write(decision: SourceStartupEvidence.Decision, error: SourceStartupEvidence.Error = SourceStartupEvidence.Error.NONE) =
        SourceStartupEvidence.write(temporary.root, snapshot, decision, error) { id }

    @Test fun `display mismatch original is unique and never creates a formal run BitsUT`() {
        val out = checkNotNull(write(SourceStartupEvidence.Decision.DISPLAY_MISMATCH))
        assertEquals(File(temporary.root, "source-startup001/startup-$id/startup.v1.json"), out)
        assertTrue(out.readText().contains("\"decision\":2,\"error\":0"))
        assertTrue(out.readText().contains("\"expected_display\":7,\"window_display\":8"))
        assertFalse(File(temporary.root, "source-link001").exists())
        assertFalse(out.readText().contains("ready")); assertFalse(out.readText().contains("success"))
    }
    @Test fun `allocation failure differs from mismatch with fixed exception category BitsUT`() {
        val out = checkNotNull(write(SourceStartupEvidence.Decision.SOURCE_ALLOCATION_FAILED,
            SourceStartupEvidence.error(java.io.IOException("private screenshot path"))))
        assertTrue(out.readText().contains("\"decision\":4,\"error\":2"))
        assertFalse(out.readText().contains("private"))
    }
    @Test fun `collision preserves complete original and cannot fake new successful write BitsUT`() {
        val out = checkNotNull(write(SourceStartupEvidence.Decision.DISPLAY_MISMATCH)); val bytes = out.readBytes()
        assertNull(write(SourceStartupEvidence.Decision.NATIVE_PATTERN_ATTEMPT))
        assertArrayEquals(bytes, out.readBytes())
    }
    @Test fun `startup preserves legacy and allocated source journals BitsUT`() {
        val run = SourceRunStore.create(temporary.root); val source = File(run.directory, "source.v1.bin").apply { writeText("partial") }
        val legacy = File(temporary.root, "source008").apply { mkdir() }.resolve("source.v1.bin").apply { writeText("legacy") }
        assertNotNull(write(SourceStartupEvidence.Decision.NATIVE_PATTERN_ATTEMPT))
        assertEquals("partial", source.readText()); assertEquals("legacy", legacy.readText())
        assertEquals(0L, SourcePosts().valid)
    }
    @Test fun `unknown unsupported and failed reads remain distinct without guessing BitsUT`() {
        assertEquals(-1, SourceStartupEvidence.read { null })
        assertEquals(-2, SourceStartupEvidence.read { throw SecurityException("private") })
        assertEquals(0, SourceStartupEvidence.read { 0 })
        val text = checkNotNull(write(SourceStartupEvidence.Decision.MAIN_LAB)).readText()
        assertTrue(text.contains("\"activity_display\":-1,\"context_display\":-2"))
    }
    @Test fun `absent binder is zero present and unknown alive not an authorization BitsUT`() {
        val out = SourceStartupEvidence.write(temporary.root, snapshot.copy(binderPresent = 0, binderAlive = -1),
            SourceStartupEvidence.Decision.NATIVE_PATTERN_ATTEMPT) { id }
        val text = checkNotNull(out).readText()
        assertTrue(text.contains("\"binder_present\":0,\"binder_alive\":-1"))
        assertFalse(text.contains("authorized")); assertFalse(text.contains("ready"))
    }
    @Test fun `blocked directory and invalid UUID fail only the observation BitsUT`() {
        File(temporary.root, "source-startup001").writeText("blocked")
        assertNull(write(SourceStartupEvidence.Decision.MAIN_LAB))
        assertNull(SourceStartupEvidence.write(temporary.root, snapshot, SourceStartupEvidence.Decision.MAIN_LAB) { "../../outside" })
        assertEquals("blocked", File(temporary.root, "source-startup001").readText())
    }
    @Test fun `exception classification is fixed and excludes custom names BitsUT`() {
        assertEquals(listOf(1, 2, 3, 4, 5), listOf(SecurityException(), java.io.IOException(),
            IllegalStateException(), IllegalArgumentException(), Exception()).map { SourceStartupEvidence.error(it).code })
    }
}
