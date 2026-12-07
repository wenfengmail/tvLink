package dev.tvlink.phone

import org.junit.Assert.*
import org.junit.Test
import dev.tvlink.phone.SourceCleanupPolicy.*

class SourceScopedRecoveryTest {
    private val c = DebugSourcePolicy.COMPONENT
    private val scope = Scope(true, true, true, 10_123, 10_123, 75, 7060, c, setOf(7015))
    private val seed = Task(7015, 0, c, c, null, c)
    private val clean = Recovery(true, true, true, true, true, setOf(7015), setOf(7015),
        Snapshot(listOf(seed), true, true, 10_123, true))
    private fun result(r: Recovery = clean, s: Scope = scope) = SourceCleanupPolicy.recover(s, r)
    @Test fun `explicit already clear exact source can return idle retaining seed`() {
        assertEquals(Result.EMPTY, result()); assertEquals(setOf(7015), clean.packageTaskIds)
    }
    @Test fun `normal cleanup and automatic calls cannot recover`() {
        assertEquals(Result.SCOPE, result(clean.copy(explicit = false)))
        assertEquals(Result.NO_FIRST_FAILURE, result(clean.copy(firstFailure = false)))
    }
    @Test fun `dead or replaced owner blocks even after display disappears`() {
        for (s in listOf(clean.snapshot.copy(ownerAlive = false), clean.snapshot.copy(currentOwner = false)))
            assertEquals(Result.OWNER, result(clean.copy(snapshot = s)))
    }
    @Test fun `changed UID and signature block`() {
        assertEquals(Result.UID, result(clean.copy(snapshot = clean.snapshot.copy(uid = 10_124))))
        assertEquals(Result.SIGNATURE, result(clean.copy(signatureMatches = false)))
    }
    @Test fun `unknown task on old display never gets removed`() {
        assertEquals(Result.EXTRA_TASK, result(clean.copy(snapshot = clean.snapshot.copy(
            tasks = listOf(seed, Task(7061, 75, null, null, null, null))))))
    }
    @Test fun `old task running migrated or dormant in raw recents blocks`() {
        assertEquals(Result.TASK_RESIDENT, result(clean.copy(taskIds = setOf(7015, 7060))))
        assertEquals(Result.TASK_RESIDENT, result(clean.copy(packageTaskIds = setOf(7015, 7060))))
    }
    @Test fun `unknown target tasks anywhere block including empty raw identity`() {
        assertEquals(Result.UNKNOWN_IDENTITY, result(clean.copy(packageTaskIds = setOf(7015, 7061))))
        assertEquals(Result.UNKNOWN_IDENTITY, result(clean.copy(snapshot = clean.snapshot.copy(
            tasks = listOf(seed, seed.copy(id = 7061, display = 0))))))
    }
    @Test fun `seed deletion migration or unclassified old task cannot unlock`() {
        assertEquals(Result.PREEXISTING_CHANGED, result(clean.copy(packageTaskIds = emptySet())))
        assertEquals(Result.PREEXISTING_CHANGED, result(clean.copy(snapshot = clean.snapshot.copy(preexistingPreserved = false))))
        assertEquals(Result.SCOPE, result(s = scope.copy(task = 7015)))
    }
    @Test fun `still resident display or live input must remain blocked`() {
        assertEquals(Result.DISPLAY_RESIDENT, result(clean.copy(displayGone = false)))
        assertEquals(Result.INPUT_ACTIVE, result(clean.copy(inputRevoked = false)))
    }
    @Test fun `third party release unverified scope and invalid identity never exempted`() {
        for (s in listOf(scope.copy(debug = false), scope.copy(source = false), scope.copy(launchVerified = false),
            scope.copy(uid = 9999), scope.copy(lockedUid = 10_124), scope.copy(component = "example.app/Main"),
            scope.copy(display = 0), scope.copy(task = -1))) assertEquals(Result.SCOPE, result(s = s))
    }
    @Test fun `unrelated third party task stays untouched`() {
        val other = Task(7200, 0, "example.app/Main", "example.app/Main", null, "example.app/Main")
        val r = clean.copy(taskIds = setOf(7015, 7200), snapshot = clean.snapshot.copy(tasks = listOf(seed, other)))
        assertEquals(Result.EMPTY, result(r)); assertEquals(listOf(seed, other), r.snapshot.tasks)
    }
}
