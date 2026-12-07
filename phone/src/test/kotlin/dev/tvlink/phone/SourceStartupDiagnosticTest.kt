package dev.tvlink.phone

import org.junit.Assert.*
import org.junit.Test

class SourceStartupDiagnosticTest {
    private val rows = mutableListOf<Pair<Int, Int>>()
    private fun observer() = SourceStartupDiagnostic { stage, error -> rows += stage to error }

    @Test fun `fixed stage codes and at most one row per stage BitsUT`() {
        val d = observer()
        repeat(3) { SourceStartupDiagnostic.Stage.entries.forEach(d::at) }
        assertEquals((0..9).map { it to 0 }, rows)
    }
    @Test fun `failure records last stage once and never invents later progress BitsUT`() {
        val d = observer(); d.at(SourceStartupDiagnostic.Stage.BEGIN); d.at(SourceStartupDiagnostic.Stage.SHELL_LAUNCH)
        d.fail(IllegalStateException("private data")); d.fail(Exception()); d.at(SourceStartupDiagnostic.Stage.BOUNDARY)
        assertEquals(listOf(0 to 0, 4 to 0, 4 to 6), rows)
    }
    @Test fun `exception categories exclude arbitrary message and class names BitsUT`() {
        val errors = listOf(java.util.concurrent.TimeoutException(), SecurityException(), java.io.IOException(),
            IllegalStateException(), IllegalArgumentException(), Exception("private"))
        errors.forEach { observer().fail(it) }
        assertEquals(listOf(2, 4, 5, 6, 7, 8), rows.map { it.second })
    }
    @Test fun `source terminal failure precedes ready and drain without changing original exception BitsUT`() {
        val d = observer(); val p = SourceEncoderPreparation(8_000); p.startAndLaunch({}, {})
        var readyCalls = 0; var drains = 0
        d.at(SourceStartupDiagnostic.Stage.PREPARE_TERMINAL)
        val e = assertThrows(IllegalStateException::class.java) {
            p.awaitBoundary({ true }, { true }, { 0 }, {
                d.observedFailure = SourceStartupDiagnostic.Failure.SOURCE_TERMINAL; true
            }, { readyCalls++; true }, { drains++ })
        }
        d.fail(e)
        assertEquals("Native source stopped before activation", e.message)
        assertEquals(0, readyCalls); assertEquals(0, drains); assertEquals(5 to 1, rows.last())
    }
    @Test fun `authorization failure retains short circuit and eight second deadline BitsUT`() {
        val d = observer(); val p = SourceEncoderPreparation(8_000); p.startAndLaunch({}, {})
        var clockReads = 0
        val e = assertThrows(IllegalStateException::class.java) {
            p.awaitBoundary({ true }, { d.observedFailure = SourceStartupDiagnostic.Failure.AUTH; false },
                { clockReads++; 0 }, { false }, { true }, {})
        }
        d.fail(e); assertEquals(0, clockReads); assertEquals(3, rows.last().second)
    }
    @Test fun `zero callbacks expire without ready progress or extended timeout BitsUT`() {
        val d = observer(); val p = SourceEncoderPreparation(8_000); p.startAndLaunch({}, {})
        var now = 0L; var drains = 0
        val e = assertThrows(IllegalStateException::class.java) {
            p.awaitBoundary({ true }, { true }, {
                if (now >= 8_000) d.observedFailure = SourceStartupDiagnostic.Failure.TIMEOUT
                now
            }, { false }, { false }, { now += 1_000; drains++ })
        }
        d.fail(e); assertEquals(8, drains); assertEquals(8_000L, now); assertEquals(2, rows.last().second)
    }
    @Test fun `read failure preserves exact thrown object and does not drain BitsUT`() {
        val d = observer(); val p = SourceEncoderPreparation(8_000); p.startAndLaunch({}, {})
        val original = java.io.IOException("private")
        val e = assertThrows(java.io.IOException::class.java) {
            p.awaitBoundary({ true }, { true }, { 0 }, {
                try { throw original } catch (error: Exception) {
                    d.observedFailure = SourceStartupDiagnostic.Failure.READ_FAILURE; throw error
                }
            }, { fail("must not read ready"); false }, { fail("must not drain") })
        }
        d.fail(e); assertSame(original, e); assertEquals(9, rows.last().second)
    }
    @Test fun `diagnostic sink failure cannot change start launch or cancellation BitsUT`() {
        val d = SourceStartupDiagnostic { _, _ -> throw java.io.IOException("sink") }
        val p = SourceEncoderPreparation(8_000); val order = mutableListOf<Int>()
        val result = p.startAndLaunch({ d.at(SourceStartupDiagnostic.Stage.START); order += 1 }) {
            d.at(SourceStartupDiagnostic.Stage.SHELL_LAUNCH); order += 2; 41
        }
        assertEquals(41, result); assertEquals(listOf(1, 2), order)
        assertFalse(p.awaitBoundary({ false }, { fail("auth"); false }, { 0 }, { false }, { true }, {}))
        d.fail(Exception())
    }
}
