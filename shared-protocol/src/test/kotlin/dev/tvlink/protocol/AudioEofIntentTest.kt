package dev.tvlink.protocol
import org.junit.Assert.*
import org.junit.Test
class AudioEofIntentTest {
    @Test fun explicitIntentBeforeEofIsNormal() { val g=AudioEofIntent();g.normal();assertTrue(g.awaitNormal()) }
    @Test fun intentDuringPendingEofIsNormal() {
        val g=AudioEofIntent();val t=Thread { Thread.sleep(20);g.normal() };t.start()
        assertTrue(g.awaitNormal());t.join()
    }
    @Test fun missingIntentRemainsUnexpectedAfterBound() {
        val g=AudioEofIntent();val start=System.nanoTime();assertFalse(g.awaitNormal())
        assertTrue(System.nanoTime()-start>=190_000_000)
    }
    @Test fun oldIntentCannotAffectNewReceiver() {
        val old=AudioEofIntent();old.normal();assertFalse(AudioEofIntent().awaitNormal())
    }
}
