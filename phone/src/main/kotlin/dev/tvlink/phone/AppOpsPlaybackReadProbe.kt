package dev.tvlink.phone

import android.content.Context
import android.os.Build
import android.os.IBinder
import android.os.Process

/** Exact Android16 API reads under shell identity; no write method, shell or guessed transaction. */
internal object AppOpsPlaybackReadProbe {
    fun observe(context: Context, uid: Int): String {
        if (!BuildConfig.DEBUG || Build.VERSION.SDK_INT != 36 || Process.myUid() != 2000)
            return "APPOPS_READ_UNSUPPORTED writeEnabled=false"
        return try {
            val packages = context.packageManager.getPackagesForUid(uid)?.toSet()
            check(packages == setOf(AppOpsPlaybackLease.PACKAGE))
            check(context.packageManager.getPackageUid(AppOpsPlaybackLease.PACKAGE, 0) == uid)
            val manager = Class.forName("android.app.AppOpsManager")
            val code = manager.getField("OP_PLAY_AUDIO").getInt(null)
            val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
                .invoke(null, "appops") as IBinder
            val api = Class.forName("com.android.internal.app.IAppOpsService")
            val service = Class.forName("com.android.internal.app.IAppOpsService\$Stub")
                .getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            fun raw(result: Any?, packageEntry: Boolean): Int? {
                if (result == null) return null
                val rows = result as? List<*> ?: error("Unknown rows")
                check(rows.size <= 1)
                val entries = rows.flatMap { row ->
                    checkNotNull(row)
                    val type = Class.forName("android.app.AppOpsManager\$PackageOps")
                    check(type.getMethod("getUid").invoke(row) == uid)
                    if (packageEntry) check(type.getMethod("getPackageName").invoke(row) == AppOpsPlaybackLease.PACKAGE)
                    (type.getMethod("getOps").invoke(row) as List<*>).filterNotNull()
                }
                val entryType = Class.forName("android.app.AppOpsManager\$OpEntry")
                check(entries.size <= 1)
                val entry = entries.singleOrNull() ?: return null
                check(entryType.getMethod("getOp").invoke(entry) == code)
                return entryType.getMethod("getMode").invoke(entry) as Int
            }
            val packageRaw = raw(api.getMethod("getOpsForPackage", Int::class.javaPrimitiveType,
                String::class.java, IntArray::class.java).invoke(service, uid, AppOpsPlaybackLease.PACKAGE, intArrayOf(code)), true)
            val uidRaw = raw(api.getMethod("getUidOps", Int::class.javaPrimitiveType, IntArray::class.java)
                .invoke(service, uid, intArrayOf(code)), false)
            check(context.packageManager.getPackageUid(AppOpsPlaybackLease.PACKAGE, 0) == uid)
            check(context.packageManager.getPackagesForUid(uid)?.toSet() == setOf(AppOpsPlaybackLease.PACKAGE))
            val defaultMode = manager.getMethod("opToDefaultMode", Int::class.javaPrimitiveType).invoke(null, code) as Int
            "APPOPS_READ_ONLY defaultMode=$defaultMode packageMode=${AppOpsPlaybackLease.mode(packageRaw)} packageRaw=${packageRaw ?: "absent"} " +
                "uidMode=${AppOpsPlaybackLease.mode(uidRaw)} uidRaw=${uidRaw ?: "absent"} " +
                "writeEnabled=false restore=UNPROVEN crashGuard=UNPROVEN captureEffect=UNVERIFIED"
        } catch (_: Exception) { "APPOPS_READ_UNKNOWN writeEnabled=false restore=UNPROVEN" }
    }
}
