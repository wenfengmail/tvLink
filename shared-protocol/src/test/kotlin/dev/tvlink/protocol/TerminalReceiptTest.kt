package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.CompletableFuture

class TerminalReceiptTest {
    @Test fun cancelledAndExceptionalOffersDoNotAbortCleanup() {
        for (future in listOf(CompletableFuture<String>().apply { cancel(false) },
            CompletableFuture<String>().apply { completeExceptionally(IllegalStateException("secret")) })) {
            assertThrows(java.util.concurrent.CompletionException::class.java) {
                try { future.getNow(null) } catch (e: java.util.concurrent.CancellationException) {
                    throw java.util.concurrent.CompletionException(e)
                }
            }
            TerminalReceipt.discardOffer(future) { fail("erase on failed offer") }
        }
        val success = CompletableFuture.completedFuture("offer")
        var erased = 0
        TerminalReceipt.discardOffer(success) { erased++ }
        assertEquals(1, erased)
    }
    @Test fun terminalFirstCauseSurvivesCleanupAndReceiptIsBoundedAndRedacted() {
        val dir = File(System.getProperty("java.io.tmpdir"), "tvlink-terminal-${System.nanoTime()}").apply { mkdirs() }
        try {
            val file = File(dir, "last-terminal.json")
            val logs = mutableListOf<String>()
            val receipt = TerminalReceipt(file) { logs += it }
            val session = "0123456789ABCDEF0123456789ABCDEF"
            receipt.record(session, 42, TerminalReceipt.Stage.CLOSE, TerminalReceipt.Reason.SESSION_FAILURE,
                java.io.EOFException("PRIVATE_SECRET"), true)
            repeat(40) { receipt.record(session, 42, TerminalReceipt.Stage.CLEANUP, TerminalReceipt.Reason.SUCCESS) }
            receipt.record(session, 42, TerminalReceipt.Stage.CLOSE, TerminalReceipt.Reason.CLOSED)
            val body = file.readText()
            assertTrue(body.startsWith("{\"terminal\":{\"session\":\"$session\",\"request\":42,\"stage\":\"CLOSE\",\"reason\":\"SESSION_FAILURE\""))
            assertFalse(body.contains("PRIVATE_SECRET"))
            assertFalse(logs.any { it.contains("PRIVATE_SECRET") })
            assertEquals(33, Regex("\\\"stage\\\"").findAll(body).count())
        } finally { dir.deleteRecursively() }
    }
}
