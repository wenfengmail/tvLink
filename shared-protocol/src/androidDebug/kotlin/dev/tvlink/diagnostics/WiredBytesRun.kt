package dev.tvlink.diagnostics

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.os.Debug
import dev.tvlink.protocol.DiagnosticLoad
import dev.tvlink.protocol.SecureLink
import dev.tvlink.protocol.TcpInfo
import dev.tvlink.protocol.SecureLink.Type
import dev.tvlink.protocol.WiredBytes
import dev.tvlink.protocol.WiredBytes.Counts
import dev.tvlink.protocol.WiredBytes.Direction
import dev.tvlink.protocol.WiredSocketRoute
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** No media, app catalog, codec, shell service, display or input route exists in this session. */
internal class WiredBytesRun(
    private val context: Context, private val phone: Boolean, private val direction: Direction,
    private val state: (String) -> Unit,
) : Closeable {
    private val socket = Socket()
    private val server = if (phone) null else ServerSocket()
    private val quota = WiredBytes.Quota(context.filesDir)
    private val gate = WiredBytes.Gate(direction)
    private val trigger = CountDownLatch(1)
    private val cancelled = AtomicBoolean()
    private val source = phone == direction.phoneSends
    private var directory: File? = null
    private var journal: Journal? = null
    private var began = false
    private var counts = Counts(0, 0)
    private var writeDeadline = false

    @Volatile private var armNs: Long? = null

    fun arm() {
        if (!phone && armNs == null) {
            armNs = System.nanoTime()
            trigger.countDown()
        }
    }

    fun open(code: ByteArray) = Thread({
        var owned = socket
        var observer: AppTcpDiagnostics.SocketObserver? = null
        var result = "protocol_or_preflight_failed"
        try {
            check(quota.available(direction) && !cancelled.get())
            if (phone) socket.connect(InetSocketAddress(DiagnosticLoad.TV_IP, SecureLink.PORT), 5_000)
            else {
                val listener = checkNotNull(server)
                listener.reuseAddress = true
                listener.soTimeout = 90_000
                listener.bind(InetSocketAddress(SecureLink.PORT), 1)
                owned = listener.accept()
                accepted = owned
                listener.close()
            }
            check(!cancelled.get())
            val link = SecureLink.authenticate(owned, code, phone)
            code.fill(0)
            val route = AppWiredRoute.read(context, phone, owned)
            check(route.proof.status == WiredSocketRoute.Status.VERIFIED)
            observer = AppTcpDiagnostics.SocketObserver(owned)
            val tcp = observer.snapshot(direction.id)
            val reading = tcp.reading
            check(reading.fields[TcpInfo.Field.STATE] == 1uL &&
                reading.fields.keys.containsAll(setOf(TcpInfo.Field.BYTES_ACKED, TcpInfo.Field.BYTES_RECEIVED, TcpInfo.Field.TOTAL_RETRANS)) &&
                listOf(TcpInfo.QueueField.SEND_Q, TcpInfo.QueueField.RECV_Q).all { (reading.queues[it] ?: -1) >= 0 })
            val proof = JSONObject().put("schema", 1).put("profile", WiredBytes.PROFILE)
                .put("request", direction.id).put("session", link.sessionTag).put("source", source)
                .put("route", route.json).put("options", options(owned)).put("tcp", JSONObject(tcp.edgeJson()))
            send(link, Type.WIRED_BYTES_HELLO)
            check(gate.mutual(true, !cancelled.get(), link.read()))
            val preflight = File(quota.root, "preflight-${link.sessionTag}.json")
            check(quota.root.isDirectory || quota.root.mkdirs() || quota.root.isDirectory)
            quota.seal(preflight, proof.toString() + "\n")
            state("已认证 · 双端已选择有线字节诊断")
            if (phone) {
                while (true) {
                    val offer = link.read()
                    if (offer.type == Type.PING && offer.request == 0L && offer.bytes.isEmpty()) continue
                    check(direction.matches(offer, Type.WIRED_BYTES_OFFER))
                    break
                }
                claim(owned, link)
                send(link, Type.WIRED_BYTES_READY)
            } else {
                val until = System.nanoTime() + 90 * WiredBytes.NS
                while (!trigger.await(1, TimeUnit.SECONDS)) {
                    check(!cancelled.get() && System.nanoTime() < until)
                    link.write(Type.PING)
                }
                claim(owned, link)
                send(link, Type.WIRED_BYTES_OFFER)
                check(direction.matches(link.read(), Type.WIRED_BYTES_READY))
            }
            check(gate.begin(!cancelled.get()))
            state("正在执行有线公共字节诊断（无视频）")
            val evidence = checkNotNull(journal)
            if (source) send(link, Type.WIRED_BYTES_BEGIN)
            else check(direction.matches(link.read(), Type.WIRED_BYTES_BEGIN))
            began = true
            result = transfer(link, evidence, observer)
        } catch (e: Exception) {
            result = when {
                cancelled.get() -> "cancelled"
                e is SocketTimeoutException -> "timeout"
                else -> e.javaClass.simpleName
            }
        } finally {
            code.fill(0)
            gate.stop()
            val closed = runCatching { owned.close(); owned.isClosed }.getOrDefault(false)
            runCatching { server?.close() }
            if (owned !== socket) runCatching { socket.close() }
            observer?.afterSocketClose()
            val runDir = directory
            val finalResult = if (runDir == null) result else runCatching {
                val evidence = checkNotNull(journal)
                evidence.finish(runDir, result, counts, began, closed)
                if (began && closed) quota.seal(File(runDir, "closed-v1"), "socket_closed=1\n")
                result
            }.getOrDefault("evidence_unsealed")
            state("等待配对 · $finalResult")
        }
    }, "tvlink-wired-bytes").start()

    @Volatile private var accepted: Socket? = null

    override fun close() {
        cancelled.set(true)
        trigger.countDown()
        runCatching { server?.close() }
        runCatching { accepted?.close() }
        runCatching { socket.close() }
    }

    private fun claim(socket: Socket, link: SecureLink) {
        val route = AppWiredRoute.read(context, phone, socket)
        check(gate.claim(!cancelled.get() && (phone || armNs != null) && route.proof.status == WiredSocketRoute.Status.VERIFIED) persist@{
            val dir = quota.claim(direction) ?: return@persist false
            directory = dir
            quota.seal(File(dir, "claim-v1"), "request=${direction.id}\nsession=${link.sessionTag}\n")
            journal = Journal(direction, link.sessionTag, source).apply {
                add("claim", data = JSONObject().put("route", route.json).put("options", options(socket))
                    .put("arm_ns", armNs ?: JSONObject.NULL))
            }
            true
        })
    }

    private fun send(link: SecureLink, type: Type) = link.write(type, direction.id, direction.message(type).bytes)

    private fun options(socket: Socket): JSONObject {
        val mtu = if (Build.VERSION.SDK_INT >= 30) runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            cm?.allNetworks?.mapNotNull { cm.getLinkProperties(it) }?.singleOrNull { lp ->
                lp.interfaceName == WiredSocketRoute.INTERFACE && lp.linkAddresses.any { it.address == socket.localAddress }
            }?.mtu?.takeIf { it > 0 }
        }.getOrNull() else null
        return JSONObject().put("java_sndbuf", runCatching { socket.sendBufferSize }.getOrNull() ?: JSONObject.NULL)
            .put("java_rcvbuf", runCatching { socket.receiveBufferSize }.getOrNull() ?: JSONObject.NULL)
            .put("link_mtu", mtu ?: JSONObject.NULL)
    }

    private fun transfer(link: SecureLink, evidence: Journal, observer: AppTcpDiagnostics.SocketObserver): String {
        val start = System.nanoTime()
        val expired = AtomicBoolean()
        val alarm = executor("tvlink-bytes-limit")
        val samples = executor("tvlink-bytes-tcp")
        val timer = alarm.schedule({ expired.set(true); runCatching { link.close() } },
            (WiredBytes.SPAN_NS - (System.nanoTime() - start)).coerceAtLeast(0), TimeUnit.NANOSECONDS)
        var samplingStopped = false
        fun stopSampling() {
            if (samplingStopped) return
            samples.shutdownNow()
            check(samples.awaitTermination(1, TimeUnit.SECONDS))
            samplingStopped = true
            sample(evidence, observer, "tcp_end")
            resource(evidence, "resource_end")
        }
        try {
            evidence.add("begin", start)
            resource(evidence, "resource_begin")
            sample(evidence, observer, "tcp_begin")
            var index = 0
            samples.scheduleWithFixedDelay({
                sample(evidence, observer, "tcp")
                if (++index % 10 == 0) resource(evidence, "resource")
            }, 100, 100, TimeUnit.MILLISECONDS)
            val payloadEnd = if (source) {
                transmit(link, evidence, start)
                checkBound(start)
                link.write(Type.WIRED_BYTES_END, direction.id, counts.encode())
                System.nanoTime()
            } else receive(link, evidence, start)
            if (!timer.cancel(false) || expired.get() || payloadEnd - start >= WiredBytes.SPAN_NS) return "window_deadline"
            evidence.add("payload_end", payloadEnd)
            stopSampling()
            val encoded = counts.encode()
            if (source) {
                val ack = link.read()
                check(ack.type == Type.WIRED_BYTES_ACK && ack.request == direction.id && ack.bytes.contentEquals(encoded))
            } else link.write(Type.WIRED_BYTES_ACK, direction.id, encoded)
            evidence.add("ack")
            return if (counts.full) "complete" else "incomplete_slots"
        } catch (e: Exception) {
            if (cancelled.get()) return "cancelled"
            if (expired.get() || e is WindowDeadline) return "window_deadline"
            if (writeDeadline) return "write_deadline"
            if (e is SocketTimeoutException) return "io_timeout"
            return e.javaClass.simpleName
        } finally {
            alarm.shutdownNow()
            stopSampling()
        }
    }

    private class WindowDeadline : Exception()

    private fun checkBound(start: Long) {
        if (System.nanoTime() - start >= WiredBytes.SPAN_NS || cancelled.get()) throw WindowDeadline()
    }

    private fun transmit(link: SecureLink, evidence: Journal, start: Long) {
        val pacer = WiredBytes.Pacer(start)
        while (true) {
            val slot = pacer.next() ?: break
            val prepare = System.nanoTime()
            val payload = DiagnosticLoad.publicRecord(slot)
            val writeStart = System.nanoTime()
            if (!pacer.current(slot, writeStart)) continue
            checkBound(start)
            link.write(Type.WIRED_BYTES_DATA, direction.id, payload, slot.toLong()) { metric ->
                writeDeadline = metric.outcome == "deadline"
                evidence.add("tx", writeStart, JSONObject().put("slot", slot).put("bytes", metric.bytes)
                    .put("prepare_ns", writeStart - prepare).put("end_ns", System.nanoTime())
                    .put("total_ns", metric.elapsedNs).put("lock_ns", metric.waitNs).put("pack_ns", metric.packNs)
                    .put("encrypt_ns", metric.encryptNs).put("io_start_ns", metric.ioStartNs)
                    .put("write_ns", metric.writeNs).put("flush_ns", metric.flushNs).put("outcome", metric.outcome))
            }
            counts = Counts(counts.records + 1, counts.bytes + payload.size)
        }
    }

    private fun receive(link: SecureLink, evidence: Journal, start: Long): Long {
        val verifier = WiredBytes.Verifier(link, direction)
        val wire = SecureLink.ReadTiming()
        try {
            while (true) {
                checkBound(start)
                val message = try { link.read(wire) } catch (e: Exception) {
                    evidence.add("rx", wire.startNs, readTiming(wire, -1, -1, -1, e.javaClass.simpleName))
                    throw e
                }
                val validate = System.nanoTime()
                if (message.type == Type.WIRED_BYTES_END) {
                    check(message.request == direction.id && message.bytes.contentEquals(counts.encode()))
                    return validate
                }
                checkBound(start)
                val valid = verifier.accept(link, message)
                evidence.add("rx", wire.startNs, readTiming(wire, WiredBytes.slot(message.bytes), message.bytes.size,
                    System.nanoTime() - validate, if (valid) "ok" else "rejected"))
                check(valid)
                counts = verifier.counts
            }
        } finally {
            verifier.stop()
        }
    }

    private fun readTiming(wire: SecureLink.ReadTiming, slot: Int, bytes: Int, checkNs: Long, outcome: String) =
        JSONObject().put("slot", slot).put("bytes", bytes).put("record_bytes", wire.recordBytes)
            .put("end_ns", System.nanoTime()).put("read_ns", wire.readNs).put("decrypt_ns", wire.decryptNs)
            .put("copy_ns", wire.copyNs).put("check_ns", checkNs).put("available", wire.availableBytes).put("outcome", outcome)

    private fun sample(journal: Journal, observer: AppTcpDiagnostics.SocketObserver, phase: String) {
        val tcp = observer.snapshot(direction.id)
        journal.add(phase, tcp.startNs, JSONObject().put("info", JSONObject(tcp.edgeJson())))
    }

    private fun resource(journal: Journal, phase: String) {
        val time = System.nanoTime()
        val r = resourceMetric(context, processCpu = true)
        journal.add(phase, time, JSONObject().put("cpu_ns", r.durationNs).put("gc_count", r.gcCount)
            .put("gc_ms", Debug.getRuntimeStat("art.gc.gc-time")?.toLongOrNull() ?: -1)
            .put("heap_bytes", r.heap).put("thermal", r.thermal))
    }

    private class Journal(direction: Direction, session: String, source: Boolean) {
        private val rows = ArrayList<JSONObject>(1_100)
        private var dropped = 0
        init {
            add("header", data = JSONObject().put("schema", 1).put("profile", WiredBytes.PROFILE)
                .put("session", session).put("request", direction.id).put("source", source)
                .put("clock", "monotonic_ns").put("slots", WiredBytes.SLOTS).put("window_ns", WiredBytes.SPAN_NS)
                .put("rate_hz", WiredBytes.HZ).put("byte_budget", WiredBytes.BYTES).put("write_cutoff_ns", WiredBytes.WRITE_NS))
        }

        @Synchronized fun add(phase: String, ns: Long = System.nanoTime(), data: JSONObject = JSONObject()) {
            if (rows.size >= 1_200) { dropped++; return }
            rows.add(data.put("seq", rows.size + 1).put("event", phase).put("ns", ns))
        }

        @Synchronized fun finish(dir: File, result: String, counts: Counts, began: Boolean, closed: Boolean) {
            val terminal = JSONObject().put("seq", rows.size + 1).put("event", "terminal").put("ns", System.nanoTime())
                .put("dropped", dropped).put("result", result).put("began", began).put("socket_closed", closed)
                .put("records", counts.records).put("bytes", counts.bytes).put("missing_slots", WiredBytes.SLOTS - counts.records)
            WiredBytes.Quota(dir).seal(File(dir, "journal-v1.jsonl"), (rows + terminal).joinToString("\n", postfix = "\n"))
        }
    }

    private companion object {
        fun executor(name: String) = ScheduledThreadPoolExecutor(1) { job ->
            Thread(job, name).apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
    }
}
