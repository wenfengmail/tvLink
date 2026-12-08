package dev.tvlink.phone

import org.junit.Assert.assertEquals
import org.junit.Test
import dev.tvlink.phone.SourceCleanupPolicy.Result.*
import dev.tvlink.phone.SourceCleanupPolicy.Stage.*

class SourceOwnerDeathCleanupPolicyTest {
    private val c = DebugSourcePolicy.COMPONENT
    private val scope = SourceCleanupPolicy.Scope(true, true, true, 10123, 10123, 44, 7343, c, setOf(7000))
    private val task = SourceCleanupPolicy.Task(7343, 44, c, c, null, c)
    private fun state(vararg tasks: SourceCleanupPolicy.Task) = SourceCleanupPolicy.Snapshot(tasks.toList(), true, false, 10123, true)
    private fun p(s: SourceCleanupPolicy.Scope = scope) = SourceOwnerDeathCleanupPolicy(s, 100)
    @Test fun exactDeadOwner() { val p=p(); assertEquals(LIVE,p.evaluate(PRE_DETACH_TASKS,state(task),true,100)); assertEquals(EMPTY,p.evaluate(RESIDENCY,state(),true,101)) }
    @Test fun aliveRejected() { assertEquals(OWNER,p().evaluate(PRE_DETACH_TASKS,state(task).copy(ownerAlive=true),true,100)) }
    @Test fun replacedTargetAndOldCallbackRejected() { assertEquals(OWNER,p().evaluate(PRE_DETACH_TASKS,state(task).copy(currentOwner=false),true,100)) }
    @Test fun changedUidRejected() { assertEquals(UID,p().evaluate(PRE_DETACH_TASKS,state(task).copy(uid=10124),true,100)) }
    @Test fun changedSignatureRejected() { assertEquals(SIGNATURE,p().evaluate(PRE_DETACH_TASKS,state(task),false,100)) }
    @Test fun mainDisplayMigrationRejected() { assertEquals(WRONG_DISPLAY,p().evaluate(PRE_DETACH_TASKS,state(task.copy(display=0)),true,100)) }
    @Test fun seedRejected() { assertEquals(BEFORE_ID,p().evaluate(PRE_DETACH_TASKS,state(task.copy(id=7000)),true,100)) }
    @Test fun extraTaskRejected() { assertEquals(EXTRA_TASK,p().evaluate(PRE_DETACH_TASKS,state(task,task.copy(id=7344)),true,100)) }
    @Test fun otherUserRejected() { assertEquals(WRONG_USER,p().evaluate(PRE_DETACH_TASKS,state(task.copy(sameUser=false)),true,100)) }
    @Test fun foreignComponentsRejected() { for(t in listOf(task.copy(base="foreign/X"),task.copy(top="foreign/X"),task.copy(original="foreign/X"),task.copy(real="foreign/X"))) assertEquals(FOREIGN_COMPONENT,p().evaluate(PRE_DETACH_TASKS,state(t),true,100)) }
    @Test fun allUnknownRejected() { assertEquals(UNKNOWN_IDENTITY,p().evaluate(PRE_DETACH_TASKS,state(task.copy(base=null,top=null,real=null)),true,100)) }
    @Test fun unknownTaskRejected() { assertEquals(UNKNOWN_IDENTITY,p().evaluate(PRE_DETACH_TASKS,state(task.copy(id=7344)),true,100)) }
    @Test fun partialMetadataQualifiedTransition() { val p=p(); val s=state(task.copy(base=null,top=null)); assertEquals(TRANSITION,p.evaluate(PRE_DETACH_TASKS,s,true,100)); assertEquals(TRANSITION,p.evaluate(RELEASE,s,true,101)) }
    @Test fun timeBoundary() { assertEquals(LIVE,p().evaluate(PRE_DETACH_TASKS,state(task),true,1599)); assertEquals(TIMEOUT,p().evaluate(PRE_DETACH_TASKS,state(task),true,1600)); assertEquals(TIMEOUT,p().evaluate(PRE_DETACH_TASKS,state(task),true,99)) }
    @Test fun preexistingChangedRejected() { assertEquals(PREEXISTING_CHANGED,p().evaluate(PRE_DETACH_TASKS,state(task).copy(preexistingPreserved=false),true,100)) }
    @Test fun releaseNeedsQualification() { assertEquals(SCOPE,p().evaluate(RELEASE,state(task),true,100)) }
    @Test fun releaseFailureLatched() { val p=p(); assertEquals(LIVE,p.evaluate(PRE_DETACH_TASKS,state(task),true,100)); assertEquals(RELEASE_FAILED,p.failure(RELEASE_FAILED)); assertEquals(RELEASE_FAILED,p.evaluate(RESIDENCY,state(),true,101)); assertEquals(RELEASE_FAILED,p.failure(DETACH_FAILED)) }
    @Test fun invalidScopeRejected() { for(s in listOf(scope.copy(debug=false),scope.copy(source=false),scope.copy(launchVerified=false),scope.copy(display=0),scope.copy(task=7000),scope.copy(uid=1),scope.copy(lockedUid=10124),scope.copy(component="foreign/X"))) assertEquals(SCOPE,p(s).evaluate(PRE_DETACH_TASKS,state(task),true,100)) }
    @Test fun normalPolicyStillRejectsDeadOwner() { assertEquals(OWNER,SourceCleanupPolicy(scope,100).evaluate(PRE_DETACH_TASKS,state(task),100)) }
    @Test fun replacementAfterQualificationRejected() { val p=p(); assertEquals(LIVE,p.evaluate(PRE_DETACH_TASKS,state(task),true,100)); assertEquals(OWNER,p.evaluate(RELEASE,state(task).copy(currentOwner=false),true,101)) }
    @Test fun signatureChangeBeforeReleaseRejected() { val p=p(); assertEquals(LIVE,p.evaluate(PRE_DETACH_TASKS,state(task),true,100)); assertEquals(SIGNATURE,p.evaluate(RELEASE,state(task),false,101)) }
    @Test fun uidChangeBeforeReleaseRejected() { val p=p(); assertEquals(LIVE,p.evaluate(PRE_DETACH_TASKS,state(task),true,100)); assertEquals(UID,p.evaluate(RELEASE,state(task).copy(uid=10124),true,101)) }
    @Test fun detachFailureCannotBecomeSuccess() { val p=p(); assertEquals(DETACH_FAILED,p.failure(DETACH_FAILED)); assertEquals(DETACH_FAILED,p.evaluate(RESIDENCY,state(),true,101)) }
    @Test fun failureCannotBeRequalified() { val p=p(); assertEquals(OWNER,p.evaluate(PRE_DETACH_TASKS,state(task).copy(ownerAlive=true),true,100)); assertEquals(OWNER,p.evaluate(PRE_DETACH_TASKS,state(task),true,101)) }
}
