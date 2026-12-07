package dev.tvlink.receiver

import org.junit.Assert.*
import org.junit.Test

class CryptoTaskCompatTest {
    class Legacy(@JvmField val id: Int=42)
    open class TaskInfo(@JvmField val taskId: Int=42)
    class Recent: TaskInfo()
    class Both(@JvmField val id: Int=7, @JvmField val taskId: Int=42)
    class Missing
    class Wrong(@JvmField val id: Long=42)
    class Boxed(@JvmField val id: Int?=42)
    class Private(private val id: Int=42)
    class Static { companion object { @JvmField val id=42 } }
    private val self=CryptoTaskMetadata(true,1,CryptoComponent.SELF,CryptoComponent.SELF)
    private fun query(sdk: Int, info: Any)=CryptoTaskCompat.query {
        listOf(self.copy(current=CryptoTaskCompat.readTaskId(sdk,info)==42))
    }
    private fun failure(expected: CryptoTaskQueryFailure, result: CryptoTaskQueryResult) {
        assertNull(result.tasks)
        assertEquals(expected,result.failure)
        val snapshot=CryptoAdmissionSnapshot(true,false,true,result.tasks,1,result.failure)
        assertEquals("TASK_QUERY_UNAVAILABLE",snapshot.denial())
        val gate=CryptoAdmissionGate()
        assertEquals("TASK_QUERY_UNAVAILABLE",gate.resume(snapshot))
        assertEquals("NOT_ADMITTED",gate.start(snapshot))
        assertFalse(gate.executed)
    }
    @Test fun api26To28UsesLegacyPublicId() {
        for(sdk in 26..28) {
            assertEquals(42,CryptoTaskCompat.readTaskId(sdk,Legacy()))
            assertEquals(listOf(self),query(sdk,Legacy()).tasks)
            assertEquals(CryptoTaskQueryFailure.NONE,query(sdk,Legacy()).failure)
        }
    }
    @Test fun api29To36UsesInheritedPublicTaskId() {
        for(sdk in 29..36) {
            assertEquals(42,CryptoTaskCompat.readTaskId(sdk,Recent()))
            assertEquals(listOf(self),query(sdk,Recent()).tasks)
        }
    }
    @Test fun versionBoundaryNeverUsesOtherPresentField() {
        assertEquals(7,CryptoTaskCompat.readTaskId(28,Both()))
        assertEquals(42,CryptoTaskCompat.readTaskId(29,Both()))
        failure(CryptoTaskQueryFailure.NO_SUCH_FIELD_EXCEPTION,query(28,Recent()))
        failure(CryptoTaskQueryFailure.NO_SUCH_FIELD_EXCEPTION,query(29,Legacy()))
    }
    @Test fun missingAndPrivateFieldsRejectWithoutAccessibilityOverride() {
        failure(CryptoTaskQueryFailure.NO_SUCH_FIELD_EXCEPTION,query(28,Missing()))
        failure(CryptoTaskQueryFailure.NO_SUCH_FIELD_EXCEPTION,query(29,Missing()))
        failure(CryptoTaskQueryFailure.NO_SUCH_FIELD_EXCEPTION,query(28,Private()))
    }
    @Test fun wrongBoxedAndStaticFieldsReject() {
        for(info in listOf(Wrong(),Boxed(),Static()))
            failure(CryptoTaskQueryFailure.INVALID_FIELD_TYPE,query(28,info))
    }
    @Test fun negativeIdsRejectOnBothVersions() {
        failure(CryptoTaskQueryFailure.INVALID_TASK_ID,query(28,Legacy(-1)))
        failure(CryptoTaskQueryFailure.INVALID_TASK_ID,query(29,TaskInfo(-1)))
    }
    @Test fun zeroAndMaxIntAreValidButForeignTasksStillReject() {
        for(id in listOf(0,Int.MAX_VALUE)) {
            assertEquals(id,CryptoTaskCompat.readTaskId(28,Legacy(id)))
            assertEquals(id,CryptoTaskCompat.readTaskId(29,TaskInfo(id)))
            val result=query(28,Legacy(id))
            assertEquals(CryptoTaskQueryFailure.NONE,result.failure)
            assertEquals("FOREIGN_TASK",CryptoAdmissionSnapshot(true,false,true,result.tasks,1).denial())
        }
    }
    @Test fun exceptionAndErrorCategoriesAreFixedAndFailClosed() {
        val errors=listOf(
            NoSuchFieldError("private") to CryptoTaskQueryFailure.NO_SUCH_FIELD_ERROR,
            NoSuchFieldException("private") to CryptoTaskQueryFailure.NO_SUCH_FIELD_EXCEPTION,
            SecurityException("private") to CryptoTaskQueryFailure.SECURITY_EXCEPTION,
            IllegalAccessException("private") to CryptoTaskQueryFailure.ILLEGAL_ACCESS_EXCEPTION,
            IllegalStateException("private") to CryptoTaskQueryFailure.OTHER_EXCEPTION,
            LinkageError("private") to CryptoTaskQueryFailure.OTHER_ERROR)
        for((error,expected) in errors)failure(expected,CryptoTaskCompat.query { throw error })
    }
    @Test fun failureAfterFirstTaskDiscardsWholeQuery() {
        failure(CryptoTaskQueryFailure.NO_SUCH_FIELD_EXCEPTION,CryptoTaskCompat.query {
            listOf(Legacy(),Missing()).map { self.copy(current=CryptoTaskCompat.readTaskId(28,it)==42) }
        })
    }
    @Test fun emptySuccessRemainsTaskCountDenialAndFailureNeverAdmits() {
        val result=CryptoTaskCompat.query { emptyList() }
        assertEquals(emptyList<CryptoTaskMetadata>(),result.tasks)
        assertEquals(CryptoTaskQueryFailure.NONE,result.failure)
        assertEquals("TASK_COUNT",CryptoAdmissionSnapshot(true,false,true,result.tasks,1,result.failure).denial())
        assertEquals("TASK_QUERY_UNAVAILABLE",CryptoAdmissionSnapshot(true,false,true,listOf(self),1,
            CryptoTaskQueryFailure.SECURITY_EXCEPTION).denial())
    }
}
