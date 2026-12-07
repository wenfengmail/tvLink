package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test

class ProbeUiStateTest {
    @Test fun `disconnect clears first frame and ignores delayed callbacks BitsUT`() {
        val ui = ProbeUiState()
        val owner = Any()
        ui.connect(owner)
        assertTrue(ui.authenticated(owner))
        assertTrue(ui.start(owner, 1))
        assertTrue(ui.ready(owner, 1))
        assertEquals(1L, ui.inputRequest)
        assertTrue(ui.disconnect(owner))
        assertEquals(ProbeUiState.Phase.DISCONNECTED, ui.phase)
        assertNull(ui.inputRequest)
        assertFalse(ui.ready(owner, 1))
        assertFalse(ui.returned(owner, 1))
        assertFalse(ui.authenticated(owner))
    }

    @Test fun `cancel during startup keeps wall and blocks old request BitsUT`() {
        val ui = ProbeUiState()
        val owner = Any()
        ui.connect(owner)
        assertTrue(ui.authenticated(owner))
        assertTrue(ui.start(owner, 8))
        assertFalse(ui.ready(owner, 7))
        assertFalse(ui.returned(owner, 9))
        assertTrue(ui.exiting(owner, 8))
        assertFalse(ui.ready(owner, 8))
        assertNull(ui.inputRequest)
        assertTrue(ui.returned(owner, 8))
        assertEquals(ProbeUiState.Phase.WALL, ui.phase)
        assertFalse(ui.start(owner, 8))
        assertTrue(ui.start(owner, 9))
        assertFalse(ui.returned(owner, 8))
        assertTrue(ui.ready(owner, 9))
        assertEquals(9L, ui.inputRequest)
    }

    @Test fun `reconnect can reuse request number but cannot reuse old owner BitsUT`() {
        val ui = ProbeUiState()
        val old = Any()
        val current = Any()
        ui.connect(old)
        assertTrue(ui.authenticated(old))
        assertTrue(ui.start(old, 1))
        ui.connect(current)
        assertFalse(ui.authenticated(old))
        assertTrue(ui.authenticated(current))
        assertTrue(ui.start(current, 1))
        assertFalse(ui.ready(old, 1))
        assertFalse(ui.disconnect(old))
        assertFalse(ui.returned(old, 1))
        assertTrue(ui.ready(current, 1))
    }
}
