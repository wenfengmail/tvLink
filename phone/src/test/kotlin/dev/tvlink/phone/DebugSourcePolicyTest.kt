package dev.tvlink.phone

import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import org.junit.Assert.*
import org.junit.Test

class DebugSourcePolicyTest {
    private val phone = 10_100
    private val signer = setOf(DebugSourcePolicy.DEBUG_SIGNER)
    private val entry = SessionTaskPolicy.Entry(DebugSourcePolicy.PACKAGE, DebugSourcePolicy.ACTIVITY, 10_101,
        true, true, ApplicationInfo.FLAG_DEBUGGABLE, ActivityInfo.LAUNCH_MULTIPLE,
        ActivityInfo.DOCUMENT_LAUNCH_NONE, null, false, false, null)

    private fun resolve(e: SessionTaskPolicy.Entry = entry, debug: Boolean = true, launcher: Boolean = true,
                        phoneSigners: Set<String> = signer, sourceSigners: Set<String> = signer) =
        DebugSourcePolicy.resolve(debug, e, launcher, phone, phoneSigners, sourceSigners)

    @Test fun `fixed debug source is separate from ordinary launch BitsUT`() {
        assertEquals(DebugSourcePolicy.COMPONENT, resolve()?.root)
        assertNull(SessionTaskPolicy.resolve(entry) { null })
        for (pkg in listOf("dev.tvlink.phone", "dev.tvlink.receiver", "dev.tvlink.other")) {
            assertNull(SessionTaskPolicy.resolve(entry.copy(packageName = pkg)) { null })
        }
    }

    @Test fun `release missing launcher or different component is rejected BitsUT`() {
        assertNull(resolve(debug = false)); assertNull(resolve(launcher = false))
        assertNull(resolve(entry.copy(packageName = "other.source")))
        assertNull(resolve(entry.copy(name = "dev.tvlink.testsource.OtherActivity")))
    }

    @Test fun `both APKs must carry exactly the reviewed debug signer BitsUT`() {
        assertNull(resolve(phoneSigners = emptySet()))
        assertNull(resolve(sourceSigners = emptySet()))
        assertNull(resolve(phoneSigners = setOf("wrong"), sourceSigners = setOf("wrong")))
        assertNull(resolve(sourceSigners = signer + "second"))
    }

    @Test fun `source must be a distinct debuggable public application UID BitsUT`() {
        for (bad in listOf(entry.copy(uid = phone), entry.copy(uid = 2000), entry.copy(applicationFlags = 0),
            entry.copy(applicationFlags = ApplicationInfo.FLAG_DEBUGGABLE or ApplicationInfo.FLAG_SYSTEM),
            entry.copy(applicationFlags = ApplicationInfo.FLAG_DEBUGGABLE or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP),
            entry.copy(enabled = false), entry.copy(exported = false), entry.copy(permission = "arbitrary.permission"))) {
            assertNull(resolve(bad))
        }
    }

    @Test fun `task aliases reuse documents and reparenting are rejected BitsUT`() {
        for (bad in listOf(entry.copy(target = entry.name), entry.copy(canReparent = true), entry.copy(relinquishesIdentity = true),
            entry.copy(launchMode = ActivityInfo.LAUNCH_SINGLE_TOP), entry.copy(launchMode = ActivityInfo.LAUNCH_SINGLE_TASK),
            entry.copy(documentMode = ActivityInfo.DOCUMENT_LAUNCH_ALWAYS))) assertNull(resolve(bad))
    }

    @Test fun `source Binder caller is phone UID only in debug BitsUT`() {
        assertTrue(DebugSourcePolicy.callerAllowed(true, phone, phone))
        assertFalse(DebugSourcePolicy.callerAllowed(false, phone, phone))
        for (uid in listOf(0, 2000, entry.uid, phone + 2)) assertFalse(DebugSourcePolicy.callerAllowed(true, uid, phone))
        assertFalse(DebugSourcePolicy.callerAllowed(true, 2000, 2000))
    }

    @Test fun `source fresh task uses existing preservation identity checks BitsUT`() {
        val launch = resolve()!!
        val task = SessionTaskPolicy.Task(20, 3, launch.root, launch.packageName)
        assertEquals(task, SessionTaskPolicy.fresh(listOf(task), setOf(8, 9), 3, launch))
        assertNull(SessionTaskPolicy.fresh(listOf(task), setOf(20), 3, launch))
        assertNull(SessionTaskPolicy.fresh(listOf(task.copy(display = 0)), emptySet(), 0, launch))
        assertNull(SessionTaskPolicy.fresh(listOf(task, task.copy(id = 21)), emptySet(), 3, launch))
    }

    @Test fun `only source UID native post can activate gate BitsUT`() {
        val gate = SourcePostGate(entry.uid, 3)
        assertFalse(gate.ready)
        assertFalse(gate.post(phone, 3, 1920, 1080, 60_000, 0, 100, 110))
        assertFalse(gate.post(entry.uid, 0, 1920, 1080, 60_000, 0, 100, 110))
        assertFalse(gate.post(entry.uid, 3, 1280, 720, 60_000, 0, 100, 110))
        assertFalse(gate.post(entry.uid, 3, 1920, 1080, 50_000, 0, 100, 110))
        assertFalse(gate.post(entry.uid, 3, 1920, 1080, 60_000, 108_000, 100, 110))
        assertFalse(gate.post(entry.uid, 3, 1920, 1080, 60_000, 0, 100, 99))
        assertTrue(gate.post(entry.uid, 3, 1920, 1080, 60_000, 0, 100, 110))
        assertTrue(gate.ready)
        assertFalse(gate.post(entry.uid, 3, 1920, 1080, 60_000, 1, 120, 130))
    }

    @Test fun `cancel return and replacement cannot reuse source post readiness BitsUT`() {
        val old = SourcePostGate(entry.uid, 3)
        old.close()
        assertFalse(old.post(entry.uid, 3, 1920, 1080, 60_000, 0, 100, 110))
        val fresh = SourcePostGate(entry.uid, 4)
        assertFalse(fresh.ready)
        assertFalse(fresh.post(entry.uid, 3, 1920, 1080, 60_000, 0, 100, 110))
        assertTrue(fresh.post(entry.uid, 4, 1920, 1080, 60_000, 0, 100, 110))
        fresh.close()
        assertFalse(fresh.ready)
    }
}
