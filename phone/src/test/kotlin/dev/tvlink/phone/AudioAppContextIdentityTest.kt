package dev.tvlink.phone

import org.junit.Assert.*
import org.junit.Test

class AudioAppContextIdentityTest {
    private val shell = "com.android.shell"
    @Test fun realLoadedApkMustBelongToShellProcess() {
        assertEquals(0, AudioAppContextIdentity.loadedRejection(2000,2000,shell))
        assertEquals(1, AudioAppContextIdentity.loadedRejection(10001,10001,shell))
        assertEquals(2, AudioAppContextIdentity.loadedRejection(2000,1000,shell))
        assertEquals(3, AudioAppContextIdentity.loadedRejection(2000,2000,"dev.tvlink.phone"))
        assertEquals(3, AudioAppContextIdentity.loadedRejection(2000,2000,null))
    }
    @Test fun independentShellContextHasMatchingPlatformIdentity() {
        assertEquals(0, AudioAppContextIdentity.contextRejection(2000,2000,2000,shell,shell,shell,2000,shell))
    }
    @Test fun inheritedOpPackageRemainsRejectedEvenWithShellResources() {
        assertEquals(8, AudioAppContextIdentity.contextRejection(2000,2000,2000,shell,shell,"dev.tvlink.phone",2000,shell))
        assertEquals(10, AudioAppContextIdentity.contextRejection(2000,2000,2000,shell,shell,shell,2000,"dev.tvlink.phone"))
    }
    @Test fun everyContextOwnershipMismatchHasAnExplicitRejection() {
        assertEquals(1, AudioAppContextIdentity.contextRejection(10001,2000,2000,shell,shell,shell,2000,shell))
        assertEquals(4, AudioAppContextIdentity.contextRejection(2000,1000,2000,shell,shell,shell,2000,shell))
        assertEquals(5, AudioAppContextIdentity.contextRejection(2000,2000,10001,shell,shell,shell,2000,shell))
        assertEquals(6, AudioAppContextIdentity.contextRejection(2000,2000,2000,null,shell,shell,2000,shell))
        assertEquals(7, AudioAppContextIdentity.contextRejection(2000,2000,2000,shell,null,shell,2000,shell))
        assertEquals(8, AudioAppContextIdentity.contextRejection(2000,2000,2000,shell,shell,null,2000,shell))
        assertEquals(9, AudioAppContextIdentity.contextRejection(2000,2000,2000,shell,shell,shell,10001,shell))
        assertEquals(10, AudioAppContextIdentity.contextRejection(2000,2000,2000,shell,shell,shell,2000,null))
    }
    @Test fun contextFactoryFailuresReleaseCaptureAndRestoreCallerIdentity() {
        for (failure in listOf(NoSuchFieldException("mPackageInfo"), NoSuchMethodException("createAppContext"),
            IllegalAccessException("createAppContext"), IllegalStateException("UNSUPPORTED_AUDIO_LOADED_IDENTITY_2"))) {
            val events=mutableListOf<String>()
            val result=runCatching { AudioIdentityBoundary.open({events.add("validate")},
                {events.add("clear");42L},{assertEquals(42L,it);events.add("restore")},
                {throw failure},{events.add("close")}) }
            assertSame(failure,result.exceptionOrNull())
            assertEquals(listOf("validate","clear","close","restore"),events)
        }
    }
}
