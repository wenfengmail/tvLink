package dev.tvlink.phone

import android.content.pm.ApplicationInfo

/** Enumerability is not independent-display launch authority. No package lookup or launch here. */
internal object AppCatalogPolicy {
    const val VISIBILITY_NOTE = "仅显示当前可枚举的非系统桌面入口；停用、无桌面入口或可见性受限的应用可能不出现。"
    const val EMPTY_TEXT = "未枚举到非系统桌面入口。" + VISIBILITY_NOTE
    data class Candidate(val entry: SessionTaskPolicy.Entry, val label: String,
                         val explanation: SessionTaskPolicy.Explanation)

    fun thirdParty(entry: SessionTaskPolicy.Entry): Boolean =
        !entry.packageName.startsWith("dev.tvlink.") &&
            entry.applicationFlags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0

    fun rows(entries: List<Candidate>): List<Candidate> = entries.filter { thirdParty(it.entry) }
        .groupBy { it.entry.packageName }.values.map { group ->
            group.sortedWith(compareBy<Candidate> { it.explanation.launch == null }
                .thenBy { it.entry.component }.thenBy { it.label }).first()
        }.sortedWith(compareBy<Candidate> { it.label }.thenBy { it.entry.packageName }.thenBy { it.entry.component })
}
