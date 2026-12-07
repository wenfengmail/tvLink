package dev.tvlink.protocol

import dev.tvlink.protocol.ProbeEvidence.Metric
import dev.tvlink.protocol.ProbeEvidence.Outcome
import dev.tvlink.protocol.ProbeEvidence.Phase
import dev.tvlink.protocol.SecureLink.Type
import java.net.SocketTimeoutException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object DiagnosticTransfer {
    private val watchdog = ScheduledThreadPoolExecutor(1) { job ->
        Thread(job, "tvlink-diagnostic-watchdog").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    private class Limit(link: SecureLink, val start: Long = System.nanoTime()) : AutoCloseable {
        private val done = AtomicBoolean()
        @Volatile var expired = false; private set
        private val alarm = watchdog.schedule({
            if (done.compareAndSet(false, true)) {
                expired = true
                runCatching { link.close() }
            }
        }, (start + DiagnosticLoad.SECONDS * DiagnosticLoad.NS - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
        fun check() {
            if (expired || System.nanoTime() - start >= DiagnosticLoad.SECONDS * DiagnosticLoad.NS) {
                throw SocketTimeoutException("Diagnostic duration exhausted")
            }
        }
        override fun close() { done.set(true); alarm.cancel(false) }
    }

    fun send(link: SecureLink, request: Long, evidence: ProbeEvidence) {
        var count = 0L
        var bytes = 0L
        var start = System.nanoTime()
        var elapsed = -1L
        var result = Outcome.FAILED
        var recordNs = -1L
        try {
            link.write(Type.DIAGNOSTIC_BEGIN, request)
            Limit(link).use { limit ->
                start = limit.start
                val pacer = DiagnosticLoad.Pacer(start)
                evidence.record(Metric(Phase.BEGIN))
                while (true) {
                    val slot = pacer.next() ?: break
                    val t = System.nanoTime()
                    val payload = DiagnosticLoad.publicRecord(slot)
                    val prepare = System.nanoTime() - t
                    limit.check()
                    link.write(Type.DIAGNOSTIC, request, payload, slot.toLong()) { metric ->
                        val recordStart = System.nanoTime()
                        evidence.record(metric.evidence().copy(checkNs = prepare, recordNs = recordNs))
                        recordNs = System.nanoTime() - recordStart
                    }
                    count++
                    bytes += payload.size
                    if (slot == DiagnosticLoad.RECORDS) break
                }
                limit.check()
                elapsed = System.nanoTime() - start
                evidence.record(Metric(Phase.STOP, count, bytes, durationNs = elapsed))
            }
            while (true) {
                val reply = link.read()
                if (reply.type == Type.PING && reply.request == 0L && reply.bytes.isEmpty()) continue
                check(reply.type == Type.DIAGNOSTIC_ACK && reply.request == request && reply.bytes.size == 1)
                val complete = reply.bytes[0].toInt() == 1
                evidence.record(Metric(Phase.ACK, outcome = if (complete) Outcome.OK else Outcome.INCOMPLETE))
                result = if (complete && count == DiagnosticLoad.RECORDS.toLong() && bytes == DiagnosticLoad.BUDGET_BYTES) Outcome.OK else Outcome.INCOMPLETE
                break
            }
        } catch (e: Exception) {
            if (e is SocketTimeoutException || System.nanoTime() - start >= DiagnosticLoad.SECONDS * DiagnosticLoad.NS && elapsed < 0) result = Outcome.DEADLINE
            throw e
        } finally {
            evidence.record(Metric(Phase.TX_SUMMARY, count, bytes,
                durationNs = if (elapsed >= 0) elapsed else System.nanoTime() - start, outcome = result))
            evidence.finish()
        }
    }

    fun receive(link: SecureLink, request: Long, evidence: ProbeEvidence) {
        val verifier = DiagnosticLoad.Verifier(link, request)
        val wire = SecureLink.ReadTiming()
        val start = System.nanoTime()
        var elapsed = -1L
        var result = Outcome.FAILED
        var recordNs = -1L
        try {
            Limit(link, start).use { limit ->
                evidence.record(Metric(Phase.BEGIN))
                while (true) {
                    limit.check()
                    val msg = try { link.read(wire) } catch (e: Exception) {
                        evidence.record(Metric(Phase.RX, verifier.lastSlot.toLong(), wire.recordBytes.toLong(),
                            queue = wire.availableBytes, cryptoNs = wire.decryptNs, ioNs = wire.readNs,
                            outcome = if (limit.expired || e is SocketTimeoutException) Outcome.DEADLINE else Outcome.CLOSED))
                        throw e
                    }
                    if (msg.type == Type.PING && msg.request == 0L && msg.bytes.isEmpty()) continue
                    val validate = System.nanoTime()
                    val valid = msg.type == Type.DIAGNOSTIC && verifier.receive(link, msg.request, msg.bytes)
                    val record = System.nanoTime()
                    evidence.record(Metric(Phase.RX, verifier.lastSlot.toLong(), msg.bytes.size.toLong(),
                        durationNs = record - wire.startNs, queue = wire.availableBytes, cryptoNs = wire.decryptNs,
                        ioNs = wire.readNs, copyNs = wire.copyNs, checkNs = record - validate, recordNs = recordNs,
                        outcome = if (valid) Outcome.OK else Outcome.REJECTED))
                    recordNs = System.nanoTime() - record
                    check(valid) { "Invalid diagnostic record" }
                    if (verifier.lastSlot == DiagnosticLoad.RECORDS) break
                }
                limit.check()
                elapsed = System.nanoTime() - start
            }
            val complete = verifier.count == DiagnosticLoad.RECORDS && verifier.bytes == DiagnosticLoad.BUDGET_BYTES
            link.write(Type.DIAGNOSTIC_ACK, request, byteArrayOf(if (complete) 1 else 0))
            result = if (complete) Outcome.OK else Outcome.INCOMPLETE
        } catch (e: Exception) {
            if (e is SocketTimeoutException || System.nanoTime() - start >= DiagnosticLoad.SECONDS * DiagnosticLoad.NS && elapsed < 0) result = Outcome.DEADLINE
            throw e
        } finally {
            verifier.stop()
            evidence.record(Metric(Phase.RX_SUMMARY, verifier.count.toLong(), verifier.bytes,
                durationNs = if (elapsed >= 0) elapsed else System.nanoTime() - start, outcome = result))
            evidence.finish()
        }
    }
}

fun SecureLink.WriteMetric.evidence(phase: Phase = Phase.TX) = Metric(phase, frame, bytes.toLong(), durationNs = elapsedNs,
    outcome = when (outcome) { "ok" -> Outcome.OK; "deadline" -> Outcome.DEADLINE; else -> Outcome.FAILED },
    waitNs = waitNs, packNs = packNs, cryptoNs = encryptNs, ioNs = writeNs, flushNs = flushNs)

fun ProbeEvidence.writeObserver(phase: Phase = Phase.TX): (SecureLink.WriteMetric) -> Unit = { record(it.evidence(phase)) }
