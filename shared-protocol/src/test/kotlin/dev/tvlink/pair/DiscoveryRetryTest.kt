package dev.tvlink.pair
import org.junit.Assert.*
import org.junit.Test
class DiscoveryRetryTest {
    @Test fun cancelledCallbackCannotRetryNewSearch() {
        val g=DiscoveryRetry();g.begin(1);assertTrue(g.allow(1,"resolve"));assertFalse(g.allow(1,"resolve"))
        g.begin(2);assertFalse(g.allow(1,"resolve"));assertTrue(g.allow(2,"resolve"));assertFalse(g.allow(2,"resolve"))
    }
}
