package dev.tvlink.phone

import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SessionTaskPolicyTest {
    private val pkg = "example.publicapp"
    private val entry = SessionTaskPolicy.Entry(pkg, "$pkg.Main", 10_101, enabled = true,
        exported = true, applicationFlags = 0, launchMode = ActivityInfo.LAUNCH_MULTIPLE,
        documentMode = ActivityInfo.DOCUMENT_LAUNCH_NONE, target = null, canReparent = false,
        relinquishesIdentity = false, permission = null)
    private val launch = SessionTaskPolicy.Launch(pkg, entry.component, entry.component)
    private val root = entry.copy(packageName = "com.phoenix.read", name = "com.dragon.read.pages.main.MainFragmentActivity",
        launchMode = ActivityInfo.LAUNCH_SINGLE_TOP)
    private val alias = root.copy(name = "com.dragon.read.pages.splash.SplashActivity", target = root.name)
    private val aliasLaunch = SessionTaskPolicy.Launch(root.packageName, alias.component, root.component)

    private fun direct(info: SessionTaskPolicy.Entry = entry) = SessionTaskPolicy.resolve(info) { null }
    private fun resolveAlias(info: SessionTaskPolicy.Entry = alias, target: SessionTaskPolicy.Entry? = root) =
        SessionTaskPolicy.resolve(info) { target }

    @Test fun `only standard and singleTop launch modes are accepted BitsUT`() {
        assertEquals(launch, direct())
        assertEquals(launch, direct(entry.copy(launchMode = ActivityInfo.LAUNCH_SINGLE_TOP)))
        for (mode in listOf(ActivityInfo.LAUNCH_SINGLE_TASK, ActivityInfo.LAUNCH_SINGLE_INSTANCE,
            ActivityInfo.LAUNCH_SINGLE_INSTANCE_PER_TASK, -1)) assertNull(direct(entry.copy(launchMode = mode)))
    }

    @Test fun `system updated system and nonpublic components are rejected BitsUT`() {
        assertNull(direct(entry.copy(applicationFlags = ApplicationInfo.FLAG_SYSTEM)))
        assertNull(direct(entry.copy(applicationFlags = ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)))
        assertNull(direct(entry.copy(exported = false)))
        assertNull(direct(entry.copy(packageName = "dev.tvlink.phone")))
    }

    @Test fun `document reparenting and unchecked alias are rejected BitsUT`() {
        for (mode in listOf(ActivityInfo.DOCUMENT_LAUNCH_INTO_EXISTING, ActivityInfo.DOCUMENT_LAUNCH_ALWAYS,
            ActivityInfo.DOCUMENT_LAUNCH_NEVER, -1)) assertNull(direct(entry.copy(documentMode = mode)))
        assertNull(direct(entry.copy(target = "$pkg.Other")))
        assertNull(direct(entry.copy(canReparent = true)))
    }

    @Test fun `reviewed public alias launches original component and expects resolved root BitsUT`() {
        assertEquals(aliasLaunch, SessionTaskPolicy.resolve(alias) { name ->
            assertEquals(root.name, name)
            root
        })
        assertNull(resolveAlias(target = null))
    }

    @Test fun `alias lookup must match reviewed component and same package and uid BitsUT`() {
        assertNull(resolveAlias(alias.copy(name = "unreviewed.Entry")))
        assertNull(resolveAlias(alias.copy(target = "unreviewed.Root")))
        assertNull(resolveAlias(target = root.copy(packageName = "another.app")))
        assertNull(resolveAlias(target = root.copy(name = "unreviewed.Root")))
        assertNull(resolveAlias(target = root.copy(uid = root.uid + 1)))
        assertNull(resolveAlias(target = root.copy(target = alias.name)))
    }

    @Test fun `alias and target must both be enabled and publicly launchable BitsUT`() {
        assertNull(resolveAlias(alias.copy(enabled = false)))
        assertNull(resolveAlias(alias.copy(exported = false)))
        assertNull(resolveAlias(target = root.copy(enabled = false)))
        assertNull(resolveAlias(target = root.copy(exported = false)))
        assertNull(resolveAlias(target = root.copy(permission = "example.permission.START")))
    }

    @Test fun `alias and target must both avoid task reuse and reparenting BitsUT`() {
        for (mode in listOf(ActivityInfo.LAUNCH_SINGLE_TASK, ActivityInfo.LAUNCH_SINGLE_INSTANCE,
            ActivityInfo.LAUNCH_SINGLE_INSTANCE_PER_TASK)) {
            assertNull(resolveAlias(alias.copy(launchMode = mode)))
            assertNull(resolveAlias(target = root.copy(launchMode = mode)))
        }
        assertNull(resolveAlias(alias.copy(relinquishesIdentity = true)))
        assertNull(resolveAlias(target = root.copy(canReparent = true)))
        assertNull(resolveAlias(target = root.copy(documentMode = ActivityInfo.DOCUMENT_LAUNCH_INTO_EXISTING)))
    }

    @Test fun `ownership requires a fresh ID even when launcher package and display match BitsUT`() {
        val found = SessionTaskPolicy.Task(23, 7, entry.component, pkg)
        assertEquals(found, SessionTaskPolicy.fresh(listOf(found), setOf(11), 7, launch))
        assertNull(SessionTaskPolicy.fresh(listOf(found), setOf(11, 23), 7, launch))
        assertNull(SessionTaskPolicy.fresh(listOf(found.copy(id = -1)), emptySet(), 7, launch))
    }

    @Test fun `alias ownership requires expected real root and original launcher on a fresh task BitsUT`() {
        val found = SessionTaskPolicy.Task(23, 7, root.component, root.packageName, alias.component, root.component)
        assertNotNull(SessionTaskPolicy.fresh(listOf(found), setOf(11), 7, aliasLaunch))
        assertNull(SessionTaskPolicy.fresh(listOf(found), setOf(23), 7, aliasLaunch))
        for (bad in listOf(found.copy(base = alias.component), found.copy(real = alias.component),
            found.copy(original = null), found.copy(original = root.component))) {
            assertNull(SessionTaskPolicy.fresh(listOf(bad), emptySet(), 7, aliasLaunch))
        }
    }

    @Test fun `wrong display base and foreign foreground reject ownership BitsUT`() {
        val found = SessionTaskPolicy.Task(23, 7, entry.component, pkg)
        for (bad in listOf(found.copy(display = 0), found.copy(display = 8), found.copy(base = "$pkg/Other"),
            found.copy(topPackage = "another.app"))) assertNull(SessionTaskPolicy.fresh(listOf(bad), emptySet(), 7, launch))
        assertNull(SessionTaskPolicy.fresh(listOf(found.copy(display = 0)), emptySet(), 0, launch))
    }

    @Test fun `absent or multiple tasks cannot be certified BitsUT`() {
        val found = SessionTaskPolicy.Task(23, 7, entry.component, pkg)
        assertNull(SessionTaskPolicy.fresh(emptyList(), emptySet(), 7, launch))
        assertNull(SessionTaskPolicy.fresh(listOf(found, found.copy(id = 24)), emptySet(), 7, launch))
    }
}
