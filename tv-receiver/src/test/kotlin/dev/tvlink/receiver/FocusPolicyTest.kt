package dev.tvlink.receiver

import org.junit.Assert.*
import org.junit.Test

class FocusPolicyTest {
    private fun focus(wall: Boolean = true, enabled: Boolean = true, shown: Boolean = true,
                      focusable: Boolean = true, touch: Boolean = true, touchFocusable: Boolean = true,
                      focused: Boolean = false) =
        FocusPolicy.requestFocus(wall, enabled, shown, focusable, touch, touchFocusable, focused)

    @Test fun `touch mode requires the actual touch focus capability BitsUT`() {
        assertFalse(focus(touchFocusable = false))
        assertTrue(focus())
        assertTrue(focus(touch = false, touchFocusable = false))
        assertFalse(focus(focusable = false))
        assertFalse(focus(focused = true))
    }

    @Test fun `authenticated card is not actionable until the current arm callback BitsUT`() {
        val wall = FocusPolicy.currentWall(currentSession = true, live = true, request = 0)
        val authEnabled = FocusPolicy.cardEnabled(wall, allowed = false, surfaceValid = true)
        assertFalse(focus(wall, authEnabled))
        assertFalse(FocusPolicy.canLaunch(wall, authEnabled, idlePipeline = true, surfaceValid = true))
        val armedEnabled = FocusPolicy.cardEnabled(wall, allowed = true, surfaceValid = true)
        assertTrue(focus(wall, armedEnabled))
        assertTrue(FocusPolicy.canLaunch(wall, armedEnabled, idlePipeline = true, surfaceValid = true))
    }

    @Test fun `disabled hidden stale or canceled walls cannot request focus BitsUT`() {
        assertFalse(focus(enabled = false))
        assertFalse(focus(shown = false))
        assertFalse(FocusPolicy.cardEnabled(true, allowed = true, surfaceValid = false))
        assertFalse(focus(wall = FocusPolicy.currentWall(false, true, 0)))
        assertFalse(focus(wall = FocusPolicy.currentWall(true, false, 0)))
    }

    @Test fun `active request or resetting pipeline rejects duplicate launch BitsUT`() {
        fun launch(live: Boolean = true, request: Long = 0, idle: Boolean = true, surface: Boolean = true) =
            FocusPolicy.canLaunch(FocusPolicy.currentWall(true, live, request), true, idle, surface)
        assertTrue(launch())
        assertFalse(launch(request = 1))
        assertFalse(launch(idle = false))
        assertFalse(launch(surface = false))
        assertFalse(launch(live = false))
    }
}
