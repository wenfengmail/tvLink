package dev.tvlink.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import dev.tvlink.phone.SourceCleanupPolicy.Result.*
import dev.tvlink.phone.SourceCleanupPolicy.Stage.*

class SourceCleanupPolicyTest {
    private val c = DebugSourcePolicy.COMPONENT
    private val scope = SourceCleanupPolicy.Scope(true, true, true, 10_123, 10_123, 41, 7014, c, setOf(6979))
    private val task = SourceCleanupPolicy.Task(7014, 41, c, c, null, c)
    private fun state(vararg tasks: SourceCleanupPolicy.Task) =
        SourceCleanupPolicy.Snapshot(tasks.toList(), true, true, 10_123, true)
    private fun qualified(s: SourceCleanupPolicy.Scope = scope): SourceCleanupPolicy =
        SourceCleanupPolicy(s, 100).also { assertEquals(LIVE, it.evaluate(PRE_DETACH_TASKS, state(task), 100)) }

    @Test fun `single snapshot retains verified transition despite second legacy read disagreement BitsUT`() {
        val first = listOf(SessionTaskPolicy.Task(7014, 41, c, DebugSourcePolicy.PACKAGE, null, c))
        val second = listOf(first.single().copy(base = null, topPackage = null))
        val launch = SessionTaskPolicy.Launch(DebugSourcePolicy.PACKAGE, c, c)
        // 原逻辑在同次 clear 内两次读取，第二次元数据变化令 first 中的合法任务误拒绝。
        val legacyHasTask = SessionTaskPolicy.fresh(second, scope.beforeIds, 41, launch)?.id == 7014
        val legacyConfirmed = first.isEmpty() || (legacyHasTask && first.singleOrNull()?.id == 7014)
        assertFalse(legacyConfirmed)
        val p = qualified()
        assertEquals(TRANSITION, p.evaluate(POST_DETACH_TASKS, state(task.copy(base = null, top = null)), 101))
        assertEquals(EMPTY, p.evaluate(POST_DETACH_TASKS, state(), 753))
    }

    @Test fun `intact task may release under verified lease BitsUT`() {
        assertEquals(LIVE, qualified().evaluate(RELEASE, state(task), 101))
    }
    @Test fun `gone before detach is safe only in exact verified scope BitsUT`() {
        val p = SourceCleanupPolicy(scope, 100)
        assertEquals(EMPTY, p.evaluate(PRE_DETACH_TASKS, state(), 100))
        assertEquals(EMPTY, p.evaluate(RELEASE, state(), 101))
    }
    @Test fun `pause finish partial source metadata waits then gone BitsUT`() {
        val p = qualified()
        for (t in listOf(task.copy(base = null), task.copy(top = null), task.copy(base = "", top = "")))
            assertEquals(TRANSITION, p.evaluate(POST_DETACH_TASKS, state(t), 101))
        assertEquals(EMPTY, p.evaluate(RESIDENCY, state(), 1499))
    }
    @Test fun `transition before detach cannot mint lease BitsUT`() {
        val p = SourceCleanupPolicy(scope, 100)
        assertEquals(UNKNOWN_IDENTITY, p.evaluate(PRE_DETACH_TASKS, state(task.copy(base = null)), 101))
        assertEquals(SCOPE, p.evaluate(RELEASE, state(), 102))
    }
    @Test fun `all empty metadata remains unclassified BitsUT`() {
        assertEquals(UNKNOWN_IDENTITY, qualified().evaluate(POST_DETACH_TASKS,
            state(task.copy(base = null, top = null, original = null, real = null)), 101))
    }
    @Test fun `unknown fresh task id rejects even exact source components BitsUT`() {
        assertEquals(UNKNOWN_IDENTITY, qualified().evaluate(POST_DETACH_TASKS, state(task.copy(id = 7015)), 101))
    }
    @Test fun `every non source component rejects including same package different activity BitsUT`() {
        for (foreign in listOf("example.foreign/example.foreign.Main", "${DebugSourcePolicy.PACKAGE}/Other")) {
            for (t in listOf(task.copy(base = foreign), task.copy(top = foreign),
                task.copy(original = foreign), task.copy(real = foreign)))
                assertEquals(FOREIGN_COMPONENT, qualified().evaluate(POST_DETACH_TASKS, state(t), 101))
        }
    }
    @Test fun `extra task refuses empty or source transition exemption BitsUT`() {
        assertEquals(EXTRA_TASK, qualified().evaluate(POST_DETACH_TASKS,
            state(task.copy(top = null), task.copy(id = 7015)), 101))
    }
    @Test fun `before id appearing on private display immediately rejects BitsUT`() {
        assertEquals(BEFORE_ID, qualified().evaluate(POST_DETACH_TASKS, state(task.copy(id = 6979)), 101))
        assertEquals(BEFORE_ID, SourceCleanupPolicy(scope.copy(beforeIds = setOf(7014)), 100)
            .evaluate(PRE_DETACH_TASKS, state(task), 101))
    }
    @Test fun `owner death and replacement reject even gone BitsUT`() {
        for (s in listOf(state().copy(ownerAlive = false), state().copy(currentOwner = false)))
            assertEquals(OWNER, qualified().evaluate(RELEASE, s, 101))
    }
    @Test fun `uid change rejects release BitsUT`() {
        assertEquals(UID, qualified().evaluate(RELEASE, state().copy(uid = 10_124), 101))
    }
    @Test fun `wrong display and primary migration cannot clean task BitsUT`() {
        for (display in listOf(0, 42, -1))
            assertEquals(WRONG_DISPLAY, qualified().evaluate(RELEASE, state(task.copy(display = display)), 101))
    }
    @Test fun `other user task rejects even same source components BitsUT`() {
        assertEquals(WRONG_USER, qualified().evaluate(RELEASE, state(task.copy(sameUser = false)), 101))
    }
    @Test fun `preexisting loss or movement rejects even empty display BitsUT`() {
        assertEquals(PREEXISTING_CHANGED, qualified().evaluate(RESIDENCY,
            state().copy(preexistingPreserved = false), 101))
    }
    @Test fun `exact original budget refuses transition and gone at deadline BitsUT`() {
        val p = qualified()
        assertEquals(TRANSITION, p.evaluate(POST_DETACH_TASKS, state(task.copy(top = null)), 1599))
        assertEquals(TIMEOUT, p.evaluate(POST_DETACH_TASKS, state(task.copy(top = null)), 1600))
        assertEquals(TIMEOUT, p.evaluate(RELEASE, state(), 1600))
        assertEquals(TIMEOUT, p.evaluate(RESIDENCY, state(), 1601))
    }
    @Test fun `clock rollback cannot extend budget BitsUT`() {
        assertEquals(TIMEOUT, qualified().evaluate(RELEASE, state(), 99))
    }
    @Test fun `no post detach permission before pre snapshot BitsUT`() {
        assertEquals(SCOPE, SourceCleanupPolicy(scope, 100).evaluate(RELEASE, state(), 101))
    }
    @Test fun `gone and finishing exemptions unavailable outside exact debug owned scope BitsUT`() {
        for (s in listOf(scope.copy(debug = false), scope.copy(source = false), scope.copy(launchVerified = false),
            scope.copy(uid = 9999), scope.copy(lockedUid = 10_124), scope.copy(display = 0),
            scope.copy(task = -1), scope.copy(component = "example.foreign/Main"))) {
            for (snapshot in listOf(state(), state(task.copy(top = null))))
                assertEquals(SCOPE, SourceCleanupPolicy(s, 100).evaluate(PRE_DETACH_TASKS, snapshot, 101))
        }
    }
    @Test fun `formal third party fresh policy still rejects partial metadata BitsUT`() {
        val launch = SessionTaskPolicy.Launch("example.publicapp", "example.publicapp/Main", "example.publicapp/Main")
        for (t in listOf(SessionTaskPolicy.Task(7014, 41, null, "example.publicapp"),
            SessionTaskPolicy.Task(7014, 41, launch.root, null)))
            assertNull(SessionTaskPolicy.fresh(listOf(t), setOf(6979), 41, launch))
    }
    @Test fun `new foreign task after empty observation rejects release BitsUT`() {
        val p = qualified()
        assertEquals(EMPTY, p.evaluate(POST_DETACH_TASKS, state(), 101))
        assertEquals(UNKNOWN_IDENTITY, p.evaluate(RELEASE, state(task.copy(id = 7015)), 102))
    }
    @Test fun `residency continues to reject migrated verified task BitsUT`() {
        assertEquals(WRONG_DISPLAY, qualified().evaluate(RESIDENCY, state(task.copy(display = 0)), 101))
    }
}
