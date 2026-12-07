package dev.tvlink.diagnostics

import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import dev.tvlink.protocol.ProbeEvidence

fun resourceMetric(context: Context?, processCpu: Boolean = false): ProbeEvidence.Metric {
    val thermal = if (Build.VERSION.SDK_INT >= 29) {
        context?.getSystemService(PowerManager::class.java)?.currentThermalStatus ?: -1
    } else -1
    val runtime = Runtime.getRuntime()
    return ProbeEvidence.Metric(ProbeEvidence.Phase.RESOURCE,
        durationNs = if (processCpu) android.os.Process.getElapsedCpuTime() * 1_000_000L else -1,
        gcCount = Debug.getRuntimeStat("art.gc.gc-count")?.toLongOrNull() ?: -1,
        heap = runtime.totalMemory() - runtime.freeMemory(), thermal = thermal)
}

fun probeResources(context: Context?): String {
    val thermal = if (Build.VERSION.SDK_INT >= 29) {
        context?.getSystemService(PowerManager::class.java)?.currentThermalStatus?.toString()
    } else null
    val runtime = Runtime.getRuntime()
    return "resources gcCount=${Debug.getRuntimeStat("art.gc.gc-count") ?: "unmeasured"} " +
        "gcMs=${Debug.getRuntimeStat("art.gc.gc-time") ?: "unmeasured"} " +
        "heapUsedBytes=${runtime.totalMemory() - runtime.freeMemory()} thermal=${thermal ?: "unmeasured"}"
}
