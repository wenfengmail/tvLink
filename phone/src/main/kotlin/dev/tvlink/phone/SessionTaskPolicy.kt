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

    enum class Reason(val text: String) {
        DISABLED("入口或应用已停用"), NOT_EXPORTED("入口未向外部公开"), SELF("项目自有入口，不属于第三方目录"),
        SYSTEM("系统或更新的系统应用"), TASK_REUSE("启动模式需要复用或独占任务（singleTask/singleInstance 等）"),
        DOCUMENT("文档任务模式不符合独立任务要求"), REPARENT("入口允许任务重归属"),
        ALIAS_UNREVIEWED("别名入口尚未验证独立任务归属"), UID("别名 UID 不符合第三方应用要求"),
        IDENTITY("入口会放弃任务身份"), PERMISSION("入口需要额外启动权限"),
        ROOT_MISSING("别名目标入口不可见或不存在"), ROOT_COMPONENT("别名目标包名或组件不一致"),
        ROOT_UID("别名目标 UID 不一致"), ROOT_ALIAS("别名目标仍为别名"),
    }
    data class Explanation(val launch: Launch?, val reason: Reason?, val root: Boolean = false) {
        val text get() = if (launch != null) "入口规则可用，仍须实时检查现有任务" else
            "独立投屏暂不支持：" + (if (root) "目标入口：" else "") + requireNotNull(reason).text
    }
    private fun Entry.rejection(): Reason? = when {
        !enabled -> Reason.DISABLED
        !exported -> Reason.NOT_EXPORTED
        packageName.startsWith("dev.tvlink.") -> Reason.SELF
        applicationFlags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0 -> Reason.SYSTEM
        launchMode != ActivityInfo.LAUNCH_MULTIPLE && launchMode != ActivityInfo.LAUNCH_SINGLE_TOP -> Reason.TASK_REUSE
        documentMode != ActivityInfo.DOCUMENT_LAUNCH_NONE -> Reason.DOCUMENT
        canReparent -> Reason.REPARENT
        else -> null
    }

    fun resolve(launcher: Entry, lookup: (String) -> Entry?): Launch? {
        return explain(launcher, lookup).launch
    }

    fun explain(launcher: Entry, lookup: (String) -> Entry?): Explanation {
        launcher.rejection()?.let { return Explanation(null, it) }
        val rootName = launcher.target ?: return Explanation(Launch(launcher.packageName, launcher.component, launcher.component), null)
        // Only the reviewed MAIN/LAUNCHER alias is in scope; a new mapping needs its own preflight.
        if (launcher.packageName != RED_PACKAGE || launcher.name != RED_LAUNCHER || rootName != RED_ROOT)
            return Explanation(null, Reason.ALIAS_UNREVIEWED)
        if (launcher.uid < 10_000) return Explanation(null, Reason.UID)
        if (launcher.relinquishesIdentity) return Explanation(null, Reason.IDENTITY)
        if (launcher.permission != null) return Explanation(null, Reason.PERMISSION)
        val root = lookup(rootName) ?: return Explanation(null, Reason.ROOT_MISSING)
        if (root.packageName != launcher.packageName || root.name != rootName) return Explanation(null, Reason.ROOT_COMPONENT)
        if (root.uid != launcher.uid) return Explanation(null, Reason.ROOT_UID)
        if (root.target != null) return Explanation(null, Reason.ROOT_ALIAS)
        root.rejection()?.let { return Explanation(null, it, true) }
        if (root.relinquishesIdentity) return Explanation(null, Reason.IDENTITY, true)
        if (root.permission != null) return Explanation(null, Reason.PERMISSION, true)
        return Explanation(Launch(launcher.packageName, launcher.component, root.component), null)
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
    explainSessionLaunch(launcher).launch

internal fun PackageManager.explainSessionLaunch(launcher: ActivityInfo): SessionTaskPolicy.Explanation =
    SessionTaskPolicy.explain(launcher.sessionTaskEntry()) { name ->
        try {
            getActivityInfo(ComponentName(launcher.packageName, name), 0).sessionTaskEntry()
        } catch (_: PackageManager.NameNotFoundException) { null }
    }
