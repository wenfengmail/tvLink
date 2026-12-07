package dev.tvlink.protocol

/** Observation only. Numeric closed vocabulary; never exposes exception text or changes recovery. */
object VideoFailureOrigin {
    enum class Origin(val code: Int) {
        OTHER(0), PHONE_MEDIA_RESYNC(1), PHONE_VIDEO_RESYNC(2), PHONE_QUEUE_TICK(3),
        PHONE_QUEUE_OFFER(4), PHONE_WRITE(5), TV_PEER_REBIND(6), TV_RECOVERY_TICK(7),
        TV_VIDEO_READ(8), TV_CONFIG(9), TV_FRAME(10), TV_INPUT_EXPIRE(11), TV_DECODER_CALLBACK(12), PHONE_QUEUE_POLL(13)
    }
    enum class Signal(val code: Int, val message: String?) {
        OTHER(0, null), FUTURE_EPOCH(1, "future_recovery_epoch"), RETRY_LIMIT(2, "recovery_limit_2_in_10s"),
        IDR_WAIT(3, "idr_wait_1500ms"), RECEIVER_IDR_WAIT(4, "receiver_idr_wait_1500ms"),
        START_AGE(5, "video_start_age_200ms"), CONFIG_ORDER(6, "config_epoch_order"),
        FRAME_BEFORE_CONFIG(7, "frame_before_config"), DEPENDENCY_GAP(8, "delta_dependency_gap"),
        SLOT_EXPIRY(9, null), FRAME_REPLAY(10, "frame_replay"), DELTA_WITHOUT_IDR(11, "delta_without_idr")
    }
    fun signal(error: Throwable?): Signal = Signal.entries.firstOrNull { it.message != null && it.message == error?.message } ?: Signal.OTHER

    /** One initiating row and at most one each merged/rejected/secondary row per current generation.
     * currentGeneration comes from the real owner, never from a failed/stale callback. */
    class First {
        private var generation = 0L
        private var first = false
        private var merged = false
        private var rejected = false
        private var secondary = false
        @Synchronized fun record(currentGeneration: Long, failedGeneration: Long, origin: Origin,
                                 error: Throwable?, afterClose: Boolean = false,
                                 fixedSignal: Signal = signal(error)): String? {
            if (currentGeneration < generation || currentGeneration <= 0) return null
            if (currentGeneration > generation) {
                generation = currentGeneration; first = false; merged = false; rejected = false; secondary = false
            }
            val disposition = when {
                failedGeneration != currentGeneration -> { if (rejected) return null; rejected = true; 2 }
                afterClose && origin == Origin.PHONE_WRITE -> { if (secondary) return null; secondary = true; 3 }
                !first -> { first = true; 0 }
                else -> { if (merged) return null; merged = true; 1 }
            }
            return "video_failure generation=$failedGeneration ownerGeneration=$currentGeneration origin=${origin.code} signal=${fixedSignal.code} errorcategory=${TerminalReceipt.classify(error).ordinal} disposition=$disposition"
        }
    }
    /** Observer failures cannot swallow or replace a product exception. No file I/O or waits. */
    fun safely(observe: () -> Unit) { runCatching(observe) }
}
