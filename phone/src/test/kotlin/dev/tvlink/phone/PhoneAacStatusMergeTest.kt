package dev.tvlink.phone

import org.junit.Assert.*
import org.junit.Test

class PhoneAacStatusMergeTest {
    @Test fun `local AAC head cannot claim TV progress or replace remote failure`() {
        val owner = Any(); val merge = PhoneAudioStatusMerge(owner, 7)
        val head = "DEBUG_AAC_PLAYBACK_HEAD_ADVANCING_UNVERIFIED_AUDIBLE"
        assertNull(merge.merge(owner, 7, 1, PhoneAudioStatusMerge.Source.LOCAL, head))
        assertEquals(head, merge.merge(owner, 7, 1, PhoneAudioStatusMerge.Source.REMOTE, head))
        assertNull(merge.merge(owner, 7, 1, PhoneAudioStatusMerge.Source.LOCAL, "DEBUG_AAC_LOSSY_192K_AUDIBLE_UNVERIFIED"))
        assertEquals("FAILED_AAC_RECEIVE", merge.merge(owner, 7, 1, PhoneAudioStatusMerge.Source.REMOTE, "FAILED_AAC_RECEIVE"))
        assertNull(merge.merge(owner, 7, 1, PhoneAudioStatusMerge.Source.REMOTE, head))
    }
}
