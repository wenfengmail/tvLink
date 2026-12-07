package dev.tvlink.phone

import org.junit.Assert.assertEquals
import org.junit.Test

class PermissionSnapshotTest {
    @Test fun `offline invalidates previously granted shell permission BitsUT`() {
        assertEquals(PermissionSnapshot.OFFLINE, PermissionSnapshot.from(false, 13, true, 2000))
    }

    @Test fun `running service alone is not authorization BitsUT`() {
        assertEquals(PermissionSnapshot.NOT_AUTHORIZED, PermissionSnapshot.from(true, 13, false, 2000))
    }

    @Test fun `unknown and root UIDs do not qualify for shell probe BitsUT`() {
        for (uid in listOf(null, 0, 10234)) {
            assertEquals(PermissionSnapshot.UNSUPPORTED_UID, PermissionSnapshot.from(true, 13, true, uid))
        }
        assertEquals(PermissionSnapshot.AUTHORIZED_SHELL, PermissionSnapshot.from(true, 13, true, 2000))
    }

    @Test fun `version below UserService support is rejected BitsUT`() {
        assertEquals(PermissionSnapshot.UNSUPPORTED_VERSION, PermissionSnapshot.from(true, 10, true, 2000))
        assertEquals(PermissionSnapshot.UNSUPPORTED_VERSION, PermissionSnapshot.from(true, null, false, null))
    }
}
