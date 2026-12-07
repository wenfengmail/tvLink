package dev.tvlink.protocol

/** Single-owner service boundary. No extra queue, clock domain, codec or polling delay. */
object AacOutputService {
    // At most three pending outputs plus one format notification per service pass.
    const val MAX_DRAIN_CALLS = AacFormat.QUEUE_SLOTS + 1

    inline fun service(current: () -> Boolean, drain: () -> Boolean, checkAge: () -> Unit): Int {
        var calls = 0
        while (current() && calls < MAX_DRAIN_CALLS) {
            calls++
            if (!drain()) break
        }
        if (current()) checkAge()
        return calls
    }

    fun fresh(receiptNs: Long, nowNs: Long): Boolean =
        nowNs >= receiptNs && nowNs - receiptNs < AudioPcm.MAX_AGE_NS

    fun oldestAge(receipts: Collection<Long>, nowNs: Long): Long =
        receipts.minOrNull()?.let { nowNs - it } ?: -1L
}

/** One total owner shutdown budget, shared by both joins and journal sealing. */
class AacOwnerCleanupBudget(budgetMs: Long, private val clock: () -> Long = System::nanoTime) {
    init { require(budgetMs > 0) }
    private val deadline = clock() + budgetMs.coerceAtMost(2000) * 1_000_000L
    fun remainingMs(): Long = ((deadline - clock()) / 1_000_000L).coerceAtLeast(0)
}
