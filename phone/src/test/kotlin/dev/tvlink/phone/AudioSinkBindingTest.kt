package dev.tvlink.phone

import org.junit.Assert.*
import org.junit.Test

class AudioSinkBindingTest {
    @Test fun realShellAttributionAndPackageUidAreRequired() {
        AudioSinkBinding.validateIdentity(2000,2000,"com.android.shell",2000,"com.android.shell","com.android.shell")
    }
    @Test fun appPackageCannotBeAttributedToShellUid() {
        assertTrue(runCatching {
            AudioSinkBinding.validateIdentity(2000,2000,"dev.tvlink.phone",2000,"com.android.shell","com.android.shell")
        }.exceptionOrNull()?.message?.contains("UNSUPPORTED_SHELL_ATTRIBUTION")==true)
    }
    @Test fun mismatchedProcessPackageOrAttributionFailsClosed() {
        for (uids in listOf(listOf(10001,2000,2000),listOf(2000,10001,2000),listOf(2000,2000,10001))) {
            assertTrue(runCatching { AudioSinkBinding.validateIdentity(uids[0],uids[1],"com.android.shell",uids[2],"com.android.shell","com.android.shell") }.isFailure)
        }
        for (packages in listOf("dev.tvlink.phone" to "com.android.shell","com.android.shell" to "dev.tvlink.phone")) {
            assertTrue(runCatching { AudioSinkBinding.validateIdentity(2000,2000,"com.android.shell",2000,packages.first,packages.second) }.isFailure)
        }
    }
    @Test fun addressBelongsToRegisteredPlayerMix() {
        assertEquals("addr=policy123mixp:0",AudioSinkBinding.addressTag("policy123","policy123mixp:0"))
    }
    @Test fun missingForeignOrGlobalAddressHasNoFallback() {
        for ((policy,mix) in listOf(null to "policy123mixp:0","" to "policy123mixp:0","policy123" to null,
            "policy123" to "","policy123" to "0","policy123" to "othermixp:0","policy123" to "policy123mixr:0",
            "policy123" to "policy123mixp:","policy123" to "policy123mixp:0;addr=0")) {
            assertTrue(runCatching { AudioSinkBinding.addressTag(policy,mix) }.exceptionOrNull()?.message?.contains("UNSUPPORTED_REGISTERED_MIX_ADDRESS")==true)
        }
    }
    @Test fun sinkMethodFailureCleansUpAndRestoresIdentity() {
        val events=mutableListOf<String>()
        val failure=NoSuchMethodException("setAudioAttributes")
        val result=runCatching {
            AudioIdentityBoundary.open({events.add("validate")},{events.add("clear");23L},
                {assertEquals(23L,it);events.add("restore")},{
                    AudioSinkBinding.validateIdentity(2000,2000,"com.android.shell",2000,"com.android.shell","com.android.shell")
                    AudioSinkBinding.addressTag("policy","policymixp:0")
                    throw failure
                },{events.add("release_unregister")})
        }
        assertSame(failure,result.exceptionOrNull())
        assertEquals(listOf("validate","clear","release_unregister","restore"),events)
    }
}
