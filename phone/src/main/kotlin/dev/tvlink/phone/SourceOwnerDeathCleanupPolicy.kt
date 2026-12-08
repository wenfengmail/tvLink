package dev.tvlink.phone

import dev.tvlink.phone.SourceCleanupPolicy.Result
import dev.tvlink.phone.SourceCleanupPolicy.Stage

/** Service-local dead-owner lease; never grants task deletion or package/process termination. */
internal class SourceOwnerDeathCleanupPolicy(
    private val scope: SourceCleanupPolicy.Scope, private val startedMs: Long,
) {
    private var qualified = false
    private var failed: Result? = null

    fun failure(result: Result): Result {
        if (failed == null) failed = result
        return checkNotNull(failed)
    }

    fun evaluate(stage: Stage, snapshot: SourceCleanupPolicy.Snapshot,
                 signatureMatches: Boolean, nowMs: Long): Result {
        failed?.let { return it }
        val result = decide(stage, snapshot, signatureMatches, nowMs)
        if (result !in setOf(Result.LIVE, Result.EMPTY, Result.TRANSITION)) return failure(result)
        if (stage == Stage.PRE_DETACH_TASKS) qualified = true
        return result
    }

    private fun decide(stage: Stage, s: SourceCleanupPolicy.Snapshot, signature: Boolean, now: Long): Result {
        if (!scope.debug || !scope.source || !scope.launchVerified || scope.uid < 10_000 ||
            scope.uid != scope.lockedUid || scope.display <= 0 || scope.task <= 0 ||
            scope.task in scope.beforeIds || scope.component != DebugSourcePolicy.COMPONENT) return Result.SCOPE
        // Unknown is not dead: the adapter must obtain a real Binder liveness observation.
        if (!s.currentOwner || s.ownerAlive) return Result.OWNER
        if (s.uid != scope.lockedUid) return Result.UID
        if (!signature) return Result.SIGNATURE
        if (!s.preexistingPreserved) return Result.PREEXISTING_CHANGED
        if (now < startedMs || now - startedMs >= SourceCleanupPolicy.BUDGET_MS) return Result.TIMEOUT
        if (stage != Stage.PRE_DETACH_TASKS && !qualified) return Result.SCOPE
        val tasks = s.tasks.filter { it.display == scope.display }
        if (tasks.any { it.id in scope.beforeIds }) return Result.BEFORE_ID
        if (tasks.size > 1) return Result.EXTRA_TASK
        if (s.tasks.any { it.id == scope.task && it.display != scope.display }) return Result.WRONG_DISPLAY
        val t = tasks.singleOrNull() ?: return Result.EMPTY
        if (!t.sameUser) return Result.WRONG_USER
        if (t.id != scope.task) return Result.UNKNOWN_IDENTITY
        if (t.components.any { !it.isNullOrEmpty() && it != scope.component }) return Result.FOREIGN_COMPONENT
        if (t.components.none { it == scope.component }) return Result.UNKNOWN_IDENTITY
        return if (t.base == scope.component && t.top == scope.component) Result.LIVE else Result.TRANSITION
    }
}
