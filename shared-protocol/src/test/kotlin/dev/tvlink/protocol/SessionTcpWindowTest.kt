package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test

class SessionTcpWindowTest {
    @Test fun `disabled optin never admits numeric observation`() {
        val window=SessionTcpWindow(false,0)
        for(n in 0L..601L)assertFalse(window.admit(n*100000000))
    }
    @Test fun `late sampler cannot catch up with burst or extend past sixty seconds`() {
        val window=SessionTcpWindow(true,0)
        assertTrue(window.admit(0));assertFalse(window.admit(99_999_999))
        assertTrue(window.admit(5_000_000_000));assertFalse(window.admit(5_000_000_001))
        assertTrue(window.admit(59_999_999_999));assertFalse(window.admit(60_000_000_000))
    }
    @Test fun `six hundred rows and cancel are terminal observation boundaries`() {
        val window=SessionTcpWindow(true,0)
        for(n in 0L until 600)assertTrue(window.admit(n*100000000))
        assertFalse(window.admit(60000000000))
        val closed=SessionTcpWindow(true,123);closed.close();assertFalse(closed.admit(123))
    }
}
