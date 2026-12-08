package dev.tvlink.phone

import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import org.junit.Assert.*
import org.junit.Test

class AppCatalogPolicyTest {
    private val entry = SessionTaskPolicy.Entry("example.app", "example.app.Main", 10101, true, true,
        0, ActivityInfo.LAUNCH_MULTIPLE, ActivityInfo.DOCUMENT_LAUNCH_NONE, null, false, false, null)
    private fun row(e: SessionTaskPolicy.Entry = entry, label: String = "Real label") =
        AppCatalogPolicy.Candidate(e, label, SessionTaskPolicy.explain(e) { null })

    @Test fun `standard and singleTop remain available BitsUT`() {
        for (mode in listOf(ActivityInfo.LAUNCH_MULTIPLE, ActivityInfo.LAUNCH_SINGLE_TOP)) {
            val rows = AppCatalogPolicy.rows(listOf(row(entry.copy(launchMode = mode))))
            assertEquals(1, rows.size)
            assertNotNull(rows.single().explanation.launch)
        }
    }
    @Test fun `unsupported task modes stay visible without launch authority BitsUT`() {
        for (mode in listOf(ActivityInfo.LAUNCH_SINGLE_TASK, ActivityInfo.LAUNCH_SINGLE_INSTANCE,
            ActivityInfo.LAUNCH_SINGLE_INSTANCE_PER_TASK, -1)) {
            val result = AppCatalogPolicy.rows(listOf(row(entry.copy(launchMode = mode)))).single()
            assertNull(result.explanation.launch)
            assertEquals(SessionTaskPolicy.Reason.TASK_REUSE, result.explanation.reason)
        }
    }
    @Test fun `document modes remain visible but rejected BitsUT`() {
        for (mode in listOf(ActivityInfo.DOCUMENT_LAUNCH_ALWAYS, ActivityInfo.DOCUMENT_LAUNCH_INTO_EXISTING,
            ActivityInfo.DOCUMENT_LAUNCH_NEVER, -1)) {
            val result = AppCatalogPolicy.rows(listOf(row(entry.copy(documentMode = mode)))).single()
            assertNull(result.explanation.launch)
            assertEquals(SessionTaskPolicy.Reason.DOCUMENT, result.explanation.reason)
        }
    }
    @Test fun `unchecked alias is third party not a system application BitsUT`() {
        val result = AppCatalogPolicy.rows(listOf(row(entry.copy(target = "example.app.Root")))).single()
        assertEquals(SessionTaskPolicy.Reason.ALIAS_UNREVIEWED, result.explanation.reason)
        assertNull(result.explanation.launch)
    }
    @Test fun `same package selects compatible entry before component order BitsUT`() {
        val bad = row(entry.copy(name = "A", launchMode = ActivityInfo.LAUNCH_SINGLE_TASK))
        val good = row(entry.copy(name = "Z"))
        assertEquals(listOf(good), AppCatalogPolicy.rows(listOf(bad, good)))
        assertEquals(listOf(good), AppCatalogPolicy.rows(listOf(good, bad, good)))
    }
    @Test fun `multiple entries have deterministic component and package ordering BitsUT`() {
        val entries = listOf(row(entry.copy(name = "Z")), row(entry.copy(name = "A")),
            row(entry.copy(packageName = "another.app", name = "Other")))
        val expected = AppCatalogPolicy.rows(entries)
        assertEquals(2, expected.size)
        assertEquals("A", expected.last().entry.name)
        for (order in listOf(entries.reversed(), listOf(entries[1], entries[2], entries[0])))
            assertEquals(expected, AppCatalogPolicy.rows(order))
    }
    @Test fun `system updated system and all project packages excluded BitsUT`() {
        val entries = listOf(row(entry.copy(applicationFlags = ApplicationInfo.FLAG_SYSTEM)),
            row(entry.copy(applicationFlags = ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)),
            row(entry.copy(packageName = "dev.tvlink.phone")), row(entry.copy(packageName = DebugSourcePolicy.PACKAGE)))
        assertTrue(AppCatalogPolicy.rows(entries).isEmpty())
    }
    @Test fun `disabled export and reparent reasons stay visible BitsUT`() {
        for ((e, reason) in listOf(entry.copy(enabled = false) to SessionTaskPolicy.Reason.DISABLED,
            entry.copy(exported = false) to SessionTaskPolicy.Reason.NOT_EXPORTED,
            entry.copy(canReparent = true) to SessionTaskPolicy.Reason.REPARENT)) {
            val result = AppCatalogPolicy.rows(listOf(row(e))).single()
            assertEquals(reason, result.explanation.reason)
            assertNull(result.explanation.launch)
            assertNull(SessionTaskPolicy.resolve(e) { null })
        }
    }
    @Test fun `empty enumeration keeps limited visibility explanation BitsUT`() {
        assertTrue(AppCatalogPolicy.rows(emptyList()).isEmpty())
        assertTrue(AppCatalogPolicy.EMPTY_TEXT.endsWith(AppCatalogPolicy.VISIBILITY_NOTE))
        assertTrue(AppCatalogPolicy.VISIBILITY_NOTE.isNotBlank())
    }
    @Test fun `explanation and strict resolve agree on all rejected entries BitsUT`() {
        val entries = listOf(entry, entry.copy(launchMode = ActivityInfo.LAUNCH_SINGLE_TOP),
            entry.copy(launchMode = ActivityInfo.LAUNCH_SINGLE_TASK), entry.copy(target = "Other"),
            entry.copy(enabled = false), entry.copy(exported = false), entry.copy(permission = "START"))
        for (e in entries) assertEquals(SessionTaskPolicy.resolve(e) { null }, row(e).explanation.launch)
    }
    @Test fun `reviewed alias distinguishes root component uid and missing failures BitsUT`() {
        val root = entry.copy(packageName = "com.phoenix.read", name = "com.dragon.read.pages.main.MainFragmentActivity")
        val alias = root.copy(name = "com.dragon.read.pages.splash.SplashActivity", target = root.name)
        for ((target, reason) in listOf(null to SessionTaskPolicy.Reason.ROOT_MISSING,
            root.copy(name = "Other") to SessionTaskPolicy.Reason.ROOT_COMPONENT,
            root.copy(packageName = "other.app") to SessionTaskPolicy.Reason.ROOT_COMPONENT,
            root.copy(uid = root.uid + 1) to SessionTaskPolicy.Reason.ROOT_UID,
            root.copy(target = "Other") to SessionTaskPolicy.Reason.ROOT_ALIAS)) {
            val explanation = SessionTaskPolicy.explain(alias) { target }
            assertEquals(reason, explanation.reason)
            assertNull(explanation.launch)
        }
        assertNotNull(SessionTaskPolicy.explain(alias) { root }.launch)
    }
    @Test fun `reviewed alias root reports disabled permission and identity precisely BitsUT`() {
        val root = entry.copy(packageName = "com.phoenix.read", name = "com.dragon.read.pages.main.MainFragmentActivity")
        val alias = root.copy(name = "com.dragon.read.pages.splash.SplashActivity", target = root.name)
        val permissionAlias = alias.copy(permission = "START")
        val permissionRow = AppCatalogPolicy.rows(listOf(AppCatalogPolicy.Candidate(permissionAlias, "Alias",
            SessionTaskPolicy.explain(permissionAlias) { root }))).single()
        assertEquals(SessionTaskPolicy.Reason.PERMISSION, permissionRow.explanation.reason)
        assertNull(permissionRow.explanation.launch)
        for ((target, reason) in listOf(root.copy(enabled = false) to SessionTaskPolicy.Reason.DISABLED,
            root.copy(permission = "START") to SessionTaskPolicy.Reason.PERMISSION,
            root.copy(relinquishesIdentity = true) to SessionTaskPolicy.Reason.IDENTITY)) {
            val explanation = SessionTaskPolicy.explain(alias) { target }
            assertTrue(explanation.root)
            assertEquals(reason, explanation.reason)
            assertNull(explanation.launch)
        }
    }

    @Test fun `strict allowed set equals before policy including direct permission boundaries BitsUT`() {
        // 独立保留 before 的允许条件，防止 reason 重构改变原启动集合。
        fun compatible(e: SessionTaskPolicy.Entry) = e.enabled && e.exported &&
            !e.packageName.startsWith("dev.tvlink.") &&
            e.applicationFlags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0 &&
            (e.launchMode == ActivityInfo.LAUNCH_MULTIPLE || e.launchMode == ActivityInfo.LAUNCH_SINGLE_TOP) &&
            e.documentMode == ActivityInfo.DOCUMENT_LAUNCH_NONE && !e.canReparent
        fun before(e: SessionTaskPolicy.Entry, root: SessionTaskPolicy.Entry?): SessionTaskPolicy.Launch? {
            if (!compatible(e)) return null
            val target = e.target ?: return SessionTaskPolicy.Launch(e.packageName, e.component, e.component)
            if (e.packageName != "com.phoenix.read" || e.name != "com.dragon.read.pages.splash.SplashActivity" ||
                target != "com.dragon.read.pages.main.MainFragmentActivity" || e.uid < 10000 ||
                e.relinquishesIdentity || e.permission != null) return null
            root ?: return null
            if (root.packageName != e.packageName || root.name != target || root.uid != e.uid ||
                root.target != null || !compatible(root) || root.relinquishesIdentity || root.permission != null) return null
            return SessionTaskPolicy.Launch(e.packageName, e.component, root.component)
        }
        val root = entry.copy(packageName = "com.phoenix.read", name = "com.dragon.read.pages.main.MainFragmentActivity")
        val alias = root.copy(name = "com.dragon.read.pages.splash.SplashActivity", target = root.name)
        val variants = mutableListOf<SessionTaskPolicy.Entry>()
        for (base in listOf(entry, alias)) for (mode in listOf(0, 1, 2, 3, 4, -1))
            for (document in listOf(0, 1, 2, 3, -1)) for (flags in listOf(0, ApplicationInfo.FLAG_SYSTEM, ApplicationInfo.FLAG_UPDATED_SYSTEM_APP))
                for (enabled in listOf(true, false)) for (exported in listOf(true, false))
                    for (reparent in listOf(true, false)) for (identity in listOf(true, false))
                        for (permission in listOf(null, "START")) variants += base.copy(launchMode = mode,
                            documentMode = document, applicationFlags = flags, enabled = enabled, exported = exported,
                            canReparent = reparent, relinquishesIdentity = identity, permission = permission)
        val roots = listOf(null, root, root.copy(uid = root.uid + 1), root.copy(packageName = "other"),
            root.copy(name = "Other"), root.copy(target = "Other"), root.copy(enabled = false),
            root.copy(exported = false), root.copy(permission = "START"), root.copy(relinquishesIdentity = true),
            root.copy(launchMode = ActivityInfo.LAUNCH_SINGLE_TASK), root.copy(canReparent = true),
            root.copy(documentMode = ActivityInfo.DOCUMENT_LAUNCH_ALWAYS))
        for (e in variants + listOf(alias.copy(uid = 9999), alias.copy(target = "Other"),
            alias.copy(name = "Other"), entry.copy(packageName = "dev.tvlink.phone"))) for (target in roots)
            assertEquals(before(e, target), SessionTaskPolicy.resolve(e) { target })
    }
}
