package dev.tvlink.diagnostics

import android.os.Process
import android.os.SystemClock
import dev.tvlink.protocol.WifiRing
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Fixed, read-only inputs. Call only on independent diagnostic workers. */
object LinkTelemetry {
    fun clock(): JSONObject {
        val before = System.nanoTime()
        val elapsed = SystemClock.elapsedRealtimeNanos()
        val after = System.nanoTime()
        return JSONObject().put("mono_before_ns", before).put("elapsed_ns", elapsed).put("mono_after_ns", after)
    }

    fun ethernet(): JSONObject {
        val start = clock()
        val counters = JSONObject()
        for (field in listOf("rx_bytes", "tx_bytes", "rx_packets", "tx_packets", "rx_errors", "tx_errors", "rx_dropped", "tx_dropped")) {
            val value = runCatching { File("/sys/class/net/eth0/statistics/$field").bufferedReader().use { it.readLine() } }
                .getOrNull()?.toLongOrNull()?.takeIf { it >= 0 }
            counters.put(field, value ?: JSONObject.NULL)
        }
        return JSONObject().put("read_begin", start).put("read_end", clock()).put("counters", counters)
    }

    fun wifi(): String {
        val start = clock()
        val uid = Process.myUid()
        var code: Int? = null
        var status = "unavailable"
        var rows: List<Map<String, Long?>>? = null
        if (uid == 2000) {
            val child = try {
                ProcessBuilder("/system/bin/dumpsys", "-t", "3", "wifi").redirectErrorStream(true).start()
            } catch (_: IOException) { null } catch (_: SecurityException) { null }
            if (child != null) {
                val reader = FutureTask {
                    child.inputStream.bufferedReader().use { stream ->
                        val parsed = WifiRing.read(stream.lineSequence())
                        // Drain through EOF even when the expected section ended or was absent.
                        val sink = CharArray(8192)
                        while (stream.read(sink) >= 0) Unit
                        parsed
                    }
                }
                try {
                    Thread(reader, "tvlink-wifi-numeric-reader").apply { isDaemon = true; start() }
                    if (child.waitFor(5, TimeUnit.SECONDS)) {
                        code = child.exitValue()
                        rows = reader.get(1, TimeUnit.SECONDS).takeIf { code == 0 }
                        status = if (code != 0) "command_nonzero" else if (rows.isNullOrEmpty()) "ring_unavailable" else "ok"
                    } else status = "timeout"
                } catch (_: Exception) {
                    status = "read_incomplete"
                } finally {
                    if (child.isAlive) child.destroyForcibly()
                    reader.cancel(true)
                }
            }
        }
        val end = clock()
        val numeric = JSONArray()
        if (status == "ok") rows.orEmpty().forEach { row ->
            numeric.put(JSONObject().apply { row.forEach { (key, value) -> put(key, value ?: JSONObject.NULL) } })
        }
        return JSONObject().put("uid", uid).put("exit", code ?: JSONObject.NULL).put("status", status)
            .put("read_begin", start).put("read_end", end).put("rows", numeric).toString()
    }
}
