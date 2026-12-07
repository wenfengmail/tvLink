package dev.tvlink.phone

import dev.tvlink.phone.PhoneAudioStatusMerge.Source.LOCAL
import dev.tvlink.phone.PhoneAudioStatusMerge.Source.REMOTE
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PhoneAudioStatusMergeTest {
    private val owner = Any()
    private val request = 91L
    private val sent = "CAPTURE_SAMPLES_SENT_PHONE_ALSO_PLAYS"
    private val head = "PLAYBACK_HEAD_ADVANCING_UNVERIFIED_AUDIBLE"
    private val silent = "SILENT_SAMPLES_SENT"
    private val initializing = "INITIALIZING_PLAYBACK"
    private fun merge(gate: PhoneAudioStatusMerge, source: PhoneAudioStatusMerge.Source, text: String,
                      generation: Long = 1, candidateOwner: Any = owner, candidateRequest: Long = request) =
        gate.merge(candidateOwner, candidateRequest, generation, source, text)

    @Test fun localSentMustNotOverwriteRemotePlayback() {
        val gate = PhoneAudioStatusMerge(owner, request)
        assertEquals(sent, merge(gate, LOCAL, sent))
        assertEquals(head, merge(gate, REMOTE, head))
        for (text in listOf(sent, silent, "INITIALIZING", "INITIALIZING_PHONE_ALSO_PLAYS"))
            assertNull(merge(gate, LOCAL, text))
        assertNull(merge(gate, REMOTE, head))
    }

    @Test fun remoteFirstAlsoSurvivesLocalProgress() {
        val gate = PhoneAudioStatusMerge(owner, request)
        assertEquals(head, merge(gate, REMOTE, head))
        assertNull(merge(gate, LOCAL, sent))
        assertNull(merge(gate, LOCAL, silent))
    }

    @Test fun fakeLocalPlaybackCannotSupplyRemoteEvidence() {
        val gate = PhoneAudioStatusMerge(owner, request)
        assertNull(merge(gate, LOCAL, head))
        assertNull(merge(gate, LOCAL, "DEBUG_UDP_$head"))
        assertEquals(sent, merge(gate, LOCAL, sent))
        assertEquals(head, merge(gate, REMOTE, head))
    }

    @Test fun remoteDowngradeClearsHealthyEvidenceAndCanRecover() {
        val gate = PhoneAudioStatusMerge(owner, request)
        assertEquals(head, merge(gate, REMOTE, head))
        assertEquals(silent, merge(gate, REMOTE, silent))
        assertNull(merge(gate, LOCAL, sent))
        assertEquals(initializing, merge(gate, REMOTE, initializing))
        assertNull(merge(gate, LOCAL, sent))
        assertEquals(head, merge(gate, REMOTE, head))
    }

    @Test fun remoteFailureUnsupportedOffAndEndAreSticky() {
        for (terminal in listOf("FAILED_PLAYBACK", "UNSUPPORTED_PLAYBACK", "OFF", "CLOSED", "ENDED", "CANCELLED", "INVALIDATED")) {
            val gate = PhoneAudioStatusMerge(owner, request)
            assertEquals(head, merge(gate, REMOTE, head))
            assertEquals(terminal, merge(gate, REMOTE, terminal))
            assertNull(merge(gate, LOCAL, sent))
            assertNull(merge(gate, REMOTE, head))
            assertNull(merge(gate, REMOTE, terminal))
            assertTrue(gate.begin(1))
            assertNull(merge(gate, REMOTE, head))
        }
    }

    @Test fun localTerminalOverridesRemotePlayback() {
        for (terminal in listOf("FAILED_CAPTURE", "UNSUPPORTED_CAPTURE", "OFF_VIDEO_GENERATION_CHANGED")) {
            val gate = PhoneAudioStatusMerge(owner, request)
            assertEquals(head, merge(gate, REMOTE, head))
            assertEquals(terminal, merge(gate, LOCAL, terminal))
            assertNull(merge(gate, REMOTE, head))
            assertNull(merge(gate, LOCAL, sent))
        }
    }

    @Test fun oldGenerationCannotLeakIntoFreshEvidence() {
        val gate = PhoneAudioStatusMerge(owner, request)
        assertEquals(head, merge(gate, REMOTE, head))
        assertTrue(gate.begin(2))
        assertNull(merge(gate, REMOTE, head, 1))
        assertNull(merge(gate, LOCAL, "FAILED_OLD", 1))
        assertEquals(sent, merge(gate, LOCAL, sent, 2))
        assertEquals(head, merge(gate, REMOTE, head, 2))
        assertFalse(gate.begin(1))
        assertNull(merge(gate, LOCAL, sent, 2))
    }

    @Test fun foreignOwnerAndRequestCannotPromoteOrPoison() {
        val gate = PhoneAudioStatusMerge(owner, request)
        for (text in listOf(head, "FAILED_OLD")) {
            assertNull(merge(gate, REMOTE, text, candidateOwner = Any()))
            assertNull(merge(gate, REMOTE, text, candidateRequest = request + 1))
        }
        assertEquals(sent, merge(gate, LOCAL, sent))
        assertEquals(head, merge(gate, REMOTE, head))
    }

    @Test fun newSmallerRandomRequestHasIndependentGate() {
        val old = PhoneAudioStatusMerge(owner, Long.MAX_VALUE)
        assertEquals("FAILED_OLD", merge(old, LOCAL, "FAILED_OLD", candidateRequest = Long.MAX_VALUE))
        val nextOwner = Any()
        val next = PhoneAudioStatusMerge(nextOwner, 7)
        assertEquals(sent, merge(next, LOCAL, sent, candidateOwner = nextOwner, candidateRequest = 7))
        assertEquals(head, merge(next, REMOTE, head, candidateOwner = nextOwner, candidateRequest = 7))
        assertNull(merge(next, REMOTE, head, candidateOwner = owner, candidateRequest = Long.MAX_VALUE))
    }

    @Test fun cancellationRejectsLateEventsAndSameGenerationReopen() {
        val gate = PhoneAudioStatusMerge(owner, request)
        assertEquals(head, merge(gate, REMOTE, head))
        gate.cancel()
        gate.cancel()
        assertNull(merge(gate, REMOTE, head))
        assertNull(merge(gate, LOCAL, sent))
        assertFalse(gate.begin(1))
        assertTrue(gate.begin(2))
        assertNull(merge(gate, REMOTE, head, 1))
        assertEquals(sent, merge(gate, LOCAL, sent, 2))
    }

    @Test fun freshGenerationClearsTerminalWithoutRevivingOldPackets() {
        val gate = PhoneAudioStatusMerge(owner, request)
        assertEquals("FAILED_CAPTURE", merge(gate, LOCAL, "FAILED_CAPTURE"))
        assertTrue(gate.begin(2))
        assertEquals(sent, merge(gate, LOCAL, sent, 2))
        assertNull(merge(gate, REMOTE, "FAILED_OLD", 1))
        assertEquals(head, merge(gate, REMOTE, head, 2))
    }

    @Test fun duplicatesAndSameGenerationBeginAreIdempotent() {
        val gate = PhoneAudioStatusMerge(owner, request)
        assertEquals(sent, merge(gate, LOCAL, sent))
        assertNull(merge(gate, LOCAL, sent))
        assertEquals(head, merge(gate, REMOTE, head))
        assertTrue(gate.begin(1))
        assertNull(merge(gate, LOCAL, sent))
        assertNull(merge(gate, REMOTE, head))
    }

    @Test fun unknownRemoteStatusDoesNotRetainFakeHealthyPlayback() {
        val gate = PhoneAudioStatusMerge(owner, request)
        assertEquals(head, merge(gate, REMOTE, head))
        assertEquals("FUTURE_UNKNOWN", merge(gate, REMOTE, "FUTURE_UNKNOWN"))
        assertNull(merge(gate, LOCAL, sent))
    }

    @Test fun debugUdpRetainsProvenanceAndTerminalPriority() {
        val gate = PhoneAudioStatusMerge(owner, request)
        assertEquals("DEBUG_UDP_$sent", merge(gate, LOCAL, "DEBUG_UDP_$sent"))
        assertEquals("DEBUG_UDP_$head", merge(gate, REMOTE, "DEBUG_UDP_$head"))
        assertNull(merge(gate, LOCAL, "DEBUG_UDP_$silent"))
        assertEquals("FAILED_CAPTURE", merge(gate, LOCAL, "FAILED_CAPTURE"))
        assertNull(merge(gate, REMOTE, "DEBUG_UDP_$head"))
    }

    @Test fun concurrentLocalProgressCannotOverwriteRemoteHead() {
        val gate = PhoneAudioStatusMerge(owner, request)
        assertEquals(head, merge(gate, REMOTE, head))
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        try {
            val futures = (1..4).map { pool.submit<Boolean> {
                start.await()
                (1..200).all { merge(gate, LOCAL, if (it % 2 == 0) sent else silent) == null }
            } }
            start.countDown()
            futures.forEach { assertTrue(it.get(5, TimeUnit.SECONDS)) }
            assertNull(merge(gate, REMOTE, head))
        } finally { pool.shutdownNow() }
    }
}
