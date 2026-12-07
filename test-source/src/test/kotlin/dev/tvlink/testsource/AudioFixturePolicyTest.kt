package dev.tvlink.testsource
import org.junit.Assert.*
import org.junit.Test
class AudioFixturePolicyTest {
    @Test fun requiresExplicitOwnerDisplayAndSignature() {
        assertTrue(AudioFixturePolicy.requested(true,true,true,true,true))
        for(i in 0..4) { val a=BooleanArray(5){it!=i};assertFalse(AudioFixturePolicy.requested(a[0],a[1],a[2],a[3],a[4])) }
    }
}
