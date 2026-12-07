package dev.tvlink.phone
import org.junit.Assert.*
import org.junit.Test
class AudioIdentityBoundaryTest {
    @Test fun validatesBeforeClearingAndAlwaysRestores() {
        val events=mutableListOf<String>()
        val result=AudioIdentityBoundary.open({events.add("validate")},{events.add("clear");42},{assertEquals(42L,it);events.add("restore")},{events.add("open");7})
        assertEquals(7,result);assertEquals(listOf("validate","clear","open","restore"),events)
    }
    @Test fun rejectionDoesNotClear() {
        var cleared=false
        runCatching { AudioIdentityBoundary.open({error("owner")},{cleared=true;1},{fail()},{fail()}) }
        assertFalse(cleared)
    }
    @Test fun cancellationOrOwnerDeathDuringOpenRestores() {
        for(reason in listOf("cancelled","owner_dead","sink_null")) {
            val events=mutableListOf<String>()
            var resourceOpen=true
            val result=runCatching { AudioIdentityBoundary.open({},{1},{events.add("restore")},{error(reason)},
                {resourceOpen=false;events.add("cleanup")}) }
            assertTrue(result.isFailure);assertFalse(resourceOpen);assertEquals(listOf("cleanup","restore"),events)
        }
    }
}
