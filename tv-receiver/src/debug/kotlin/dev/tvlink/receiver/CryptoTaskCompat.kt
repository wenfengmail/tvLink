package dev.tvlink.receiver

import java.lang.reflect.Modifier

/** Closed categories only: never persist exception messages, class names or task IDs. */
internal enum class CryptoTaskQueryFailure {
    NONE, NO_SUCH_FIELD_ERROR, NO_SUCH_FIELD_EXCEPTION, SECURITY_EXCEPTION,
    ILLEGAL_ACCESS_EXCEPTION, INVALID_FIELD_TYPE, INVALID_TASK_ID, OTHER_EXCEPTION, OTHER_ERROR
}
internal data class CryptoTaskQueryResult(val tasks: List<CryptoTaskMetadata>?,
    val failure: CryptoTaskQueryFailure)
internal class CryptoTaskFieldFailure(val category: CryptoTaskQueryFailure): RuntimeException()

internal object CryptoTaskCompat {
    /** AOSP API28 RecentTaskInfo.id; API29+ TaskInfo.taskId. Public fields only, no fallback. */
    fun readTaskId(sdk: Int, info: Any): Int {
        val field=info.javaClass.getField(if(sdk<29) "id" else "taskId")
        if(field.type!=Int::class.javaPrimitiveType || !Modifier.isPublic(field.modifiers) ||
            Modifier.isStatic(field.modifiers))
            throw CryptoTaskFieldFailure(CryptoTaskQueryFailure.INVALID_FIELD_TYPE)
        val id=field.getInt(info)
        if(id<0)throw CryptoTaskFieldFailure(CryptoTaskQueryFailure.INVALID_TASK_ID)
        return id
    }
    fun query(read: () -> List<CryptoTaskMetadata>): CryptoTaskQueryResult = try {
        CryptoTaskQueryResult(read(),CryptoTaskQueryFailure.NONE)
    } catch(error: Throwable) {
        val category=when(error) {
            is CryptoTaskFieldFailure -> error.category
            is NoSuchFieldError -> CryptoTaskQueryFailure.NO_SUCH_FIELD_ERROR
            is NoSuchFieldException -> CryptoTaskQueryFailure.NO_SUCH_FIELD_EXCEPTION
            is SecurityException -> CryptoTaskQueryFailure.SECURITY_EXCEPTION
            is IllegalAccessException -> CryptoTaskQueryFailure.ILLEGAL_ACCESS_EXCEPTION
            is Exception -> CryptoTaskQueryFailure.OTHER_EXCEPTION
            else -> CryptoTaskQueryFailure.OTHER_ERROR
        }
        CryptoTaskQueryResult(null,category)
    }
}
