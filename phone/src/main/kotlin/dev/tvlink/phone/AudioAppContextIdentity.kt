package dev.tvlink.phone

/** Each value must be read from the real platform objects, never supplied as an override. */
internal object AudioAppContextIdentity {
    fun loadedRejection(processUid: Int, loadedUid: Int, loadedPackage: String?): Int = when {
        processUid != 2000 -> 1
        loadedUid != processUid -> 2
        loadedPackage != "com.android.shell" -> 3
        else -> 0
    }
    fun contextRejection(processUid: Int, appUid: Int, pmUid: Int, appPackage: String?,
                         contextPackage: String?, opPackage: String?, attributionUid: Int,
                         attributionPackage: String?): Int = when {
        processUid != 2000 -> 1
        appUid != processUid -> 4
        pmUid != processUid -> 5
        appPackage != "com.android.shell" -> 6
        contextPackage != "com.android.shell" -> 7
        opPackage != "com.android.shell" -> 8
        attributionUid != processUid -> 9
        attributionPackage != "com.android.shell" -> 10
        else -> 0
    }
}
