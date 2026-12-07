package dev.tvlink.phone

/** Only an immutable, launch-verified Debug source Target may mint this detach lease. */
internal class SourceCleanupPolicy(private val scope: Scope, private val startedMs: Long) {
    data class Scope(val debug: Boolean, val source: Boolean, val launchVerified: Boolean,
                     val uid: Int, val lockedUid: Int, val display: Int, val task: Int,
                     val component: String, val beforeIds: Set<Int>)
    data class Task(val id: Int, val display: Int, val base: String?, val top: String?,
                    val original: String?, val real: String?, val sameUser: Boolean = true) {
        val components get() = listOf(base, top, original, real)
        val emptyComponent get() = components.any { it.isNullOrEmpty() }
    }
    data class Snapshot(val tasks: List<Task>, val currentOwner: Boolean, val ownerAlive: Boolean,
                        val uid: Int, val preexistingPreserved: Boolean)
    enum class Stage(val code: Int) { PRE_DETACH_TASKS(1), POST_DETACH_TASKS(2), RELEASE(3), RESIDENCY(4) }
    enum class Result { LIVE, EMPTY, TRANSITION, SCOPE, OWNER, UID, BEFORE_ID, EXTRA_TASK,
        WRONG_DISPLAY, WRONG_USER, FOREIGN_COMPONENT, UNKNOWN_IDENTITY, PREEXISTING_CHANGED, TIMEOUT,
        RELEASE_FAILED, SNAPSHOT_FAILED, DETACH_FAILED, DETACHED, RELEASED,
        NO_FIRST_FAILURE, SIGNATURE, INPUT_ACTIVE, DISPLAY_RESIDENT, TASK_RESIDENT }
    private var qualified = false

    fun evaluate(stage: Stage, snapshot: Snapshot, nowMs: Long): Result {
        if (!scope.debug || !scope.source || !scope.launchVerified || scope.uid < 10_000 ||
            scope.uid != scope.lockedUid || scope.display <= 0 || scope.task <= 0 ||
            scope.component != DebugSourcePolicy.COMPONENT) return Result.SCOPE
        if (!snapshot.currentOwner || !snapshot.ownerAlive) return Result.OWNER
        if (snapshot.uid != scope.lockedUid) return Result.UID
        val onDisplay = snapshot.tasks.filter { it.display == scope.display }
        if (onDisplay.any { it.id in scope.beforeIds }) return Result.BEFORE_ID
        if (onDisplay.size > 1) return Result.EXTRA_TASK
        if (snapshot.tasks.any { it.id == scope.task && it.display != scope.display }) return Result.WRONG_DISPLAY
        if (!snapshot.preexistingPreserved) return Result.PREEXISTING_CHANGED
        if (nowMs < startedMs || nowMs - startedMs >= BUDGET_MS) return Result.TIMEOUT
        if (stage != Stage.PRE_DETACH_TASKS && !qualified) return Result.SCOPE
        val task = onDisplay.singleOrNull()
        val result = if (task == null) Result.EMPTY else {
            if (!task.sameUser) return Result.WRONG_USER
            if (task.id != scope.task) return Result.UNKNOWN_IDENTITY
            if (task.components.any { !it.isNullOrEmpty() && it != scope.component }) return Result.FOREIGN_COMPONENT
            when {
                task.base == scope.component && task.top == scope.component -> Result.LIVE
                task.components.none { it == scope.component } -> Result.UNKNOWN_IDENTITY
                stage == Stage.PRE_DETACH_TASKS -> Result.UNKNOWN_IDENTITY
                else -> Result.TRANSITION
            }
        }
        if (stage == Stage.PRE_DETACH_TASKS && result in setOf(Result.LIVE, Result.EMPTY)) qualified = true
        return result
    }

    /** Explicit recovery is an observation-only lease. It grants no task removal or package stop.
     * All original seed IDs remain protected, including dormant Recents entries.
     */
    data class Recovery(val explicit: Boolean, val firstFailure: Boolean, val signatureMatches: Boolean,
                        val inputRevoked: Boolean, val displayGone: Boolean, val taskIds: Set<Int>,
                        val packageTaskIds: Set<Int>, val snapshot: Snapshot)

    companion object {
        const val BUDGET_MS = 1_500L
        fun recover(scope: Scope, state: Recovery): Result {
            if (!state.explicit || !scope.debug || !scope.source || !scope.launchVerified ||
                scope.uid < 10_000 || scope.uid != scope.lockedUid || scope.display <= 0 || scope.task <= 0 ||
                scope.task in scope.beforeIds || scope.component != DebugSourcePolicy.COMPONENT) return Result.SCOPE
            if (!state.firstFailure) return Result.NO_FIRST_FAILURE
            val s = state.snapshot
            if (!s.currentOwner || !s.ownerAlive) return Result.OWNER
            if (s.uid != scope.lockedUid) return Result.UID
            if (!state.signatureMatches) return Result.SIGNATURE
            if (!s.preexistingPreserved || !state.packageTaskIds.containsAll(scope.beforeIds)) return Result.PREEXISTING_CHANGED
            if (!state.inputRevoked) return Result.INPUT_ACTIVE
            if (!state.displayGone) return Result.DISPLAY_RESIDENT
            if (s.tasks.any { it.display == scope.display }) return Result.EXTRA_TASK
            if (scope.task in state.taskIds || scope.task in state.packageTaskIds) return Result.TASK_RESIDENT
            if (state.packageTaskIds.any { it !in scope.beforeIds } || s.tasks.any { task ->
                    task.id !in scope.beforeIds && task.components.any { it?.substringBefore('/') == DebugSourcePolicy.PACKAGE }
                }) return Result.UNKNOWN_IDENTITY
            return Result.EMPTY
        }
    }
}
