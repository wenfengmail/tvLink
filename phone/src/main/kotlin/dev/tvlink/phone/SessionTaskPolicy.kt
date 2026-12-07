package dev.tvlink.phone

import android.content.ComponentName
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager

internal object SessionTaskPolicy {
    private const val RED_PACKAGE = "com.phoenix.read"
    private const val RED_LAUNCHER = "com.dragon.read.pages.splash.SplashActivity"
    private const val RED_ROOT = "com.dragon.read.pages.main.MainFragmentActivity"

    data class Entry(
        val packageName: String, val name: String, val uid: Int, val enabled: Boolean,
        val exported: Boolean, val applicationFlags: Int, val launchMode: Int, val documentMode: Int,
        val target: String?, val canReparent: Boolean, val relinquishesIdentity: Boolean, val permission: String?,
    ) {
        val component get() = "$packageName/$name"
    }

    data class Launch(val packageName: String, val launcher: String, val root: String)

    private fun Entry.compatible() = enabled && exported && !packageName.startsWith("dev.tvlink.") &&
        applicationFlags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0 &&
        (launchMode == ActivityInfo.LAUNCH_MULTIPLE || launchMode == ActivityInfo.LAUNCH_SINGLE_TOP) &&
        documentMode == ActivityInfo.DOCUMENT_LAUNCH_NONE && !canReparent

    fun resolve(launcher: Entry, lookup: (String) -> Entry?): Launch? {
        if (!launcher.compatible()) return null
        val rootName = launcher.target ?: return Launch(launcher.packageName, launcher.component, launcher.component)
        // Only the reviewed MAIN/LAUNCHER alias is in scope; a new mapping needs its own preflight.
        if (launcher.packageName != RED_PACKAGE || launcher.name != RED_LAUNCHER || rootName != RED_ROOT ||
            launcher.uid < 10_000 || launcher.relinquishesIdentity || launcher.permission != null) return null
        val root = lookup(rootName) ?: return null
        if (root.packageName != launcher.packageName || root.name != rootName || root.uid != launcher.uid ||
            root.target != null || !root.compatible() || root.relinquishesIdentity || root.permission != null) return null
        return Launch(launcher.packageName, launcher.component, root.component)
    }

    data class Task(val id: Int, val display: Int, val base: String?, val topPackage: String?,
                    val original: String? = null, val real: String? = null)

    fun fresh(tasks: List<Task>, existing: Set<Int>, display: Int, launch: Launch): Task? =
        tasks.singleOrNull()?.takeIf { task ->
            display > 0 && task.display == display && task.id > 0 && task.id !in existing &&
                task.base == launch.root && task.topPackage == launch.packageName &&
                (launch.launcher == launch.root || (task.original == launch.launcher && task.real == launch.root))
        }
}

internal fun ActivityInfo.sessionTaskEntry() = SessionTaskPolicy.Entry(
    packageName, name, applicationInfo.uid, enabled && applicationInfo.enabled, exported, applicationInfo.flags,
    launchMode, documentLaunchMode, targetActivity, flags and ActivityInfo.FLAG_ALLOW_TASK_REPARENTING != 0,
    flags and ActivityInfo.FLAG_RELINQUISH_TASK_IDENTITY != 0, permission,
)

internal fun PackageManager.resolveSessionLaunch(launcher: ActivityInfo): SessionTaskPolicy.Launch? =
    SessionTaskPolicy.resolve(launcher.sessionTaskEntry()) { name ->
        try {
            getActivityInfo(ComponentName(launcher.packageName, name), 0).sessionTaskEntry()
        } catch (_: PackageManager.NameNotFoundException) { null }
    }
