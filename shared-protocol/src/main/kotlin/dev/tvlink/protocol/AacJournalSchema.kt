package dev.tvlink.protocol

/** AAC numeric payloads use their own schema; PCM AudioNumericJournal fields are never reused. */
object AacJournalSchema {
    data class Event(val code: Long, val words: Int)
    val events = linkedMapOf(
        "encoder_codec_name_hash" to Event(100, 3), "decoder_codec_name_hash" to Event(101, 1),
        "authenticated_route" to Event(105, 5),
        "stage" to Event(130, 2), "stage_failure" to Event(131, 6),
        "codec_input" to Event(134, 8), "raw_codec_output" to Event(135, 10),
        "output_dequeue" to Event(136, 6), "output_service" to Event(137, 8), "output_discard" to Event(138, 5),
        "output_observation_tail" to Event(139, 4),
        "pcm_lease" to Event(140, 4), "owner_cleanup" to Event(141, 3),
        "format_field" to Event(132, 4), "format_query_failure" to Event(133, 4),
        "encoded_format" to Event(106, 4), "decoded_format" to Event(107, 3),
        "actual_csd" to Event(102, 2), "format_delay_padding" to Event(103, 2),
        "unsupported_negative_priming_pts" to Event(104, 1), "encoded" to Event(110, 5),
        "encoder_stale" to Event(111, 1), "send" to Event(112, 4),
        "source_gap_tail" to Event(113, 4), "tail_not_drained" to Event(114, 3),
        "encoder_queue_cleanup" to Event(115, 4), "receiver_queue_cleanup" to Event(125, 1),
        "receive" to Event(120, 4), "track_write" to Event(121, 4), "decoded_head" to Event(122, 8),
        "cancel_tail_not_drained" to Event(123, 5), "track_format" to Event(124, 4)
    )
    enum class Stage(val code: Long) { H1CHILD(1), H2CODEC_CREATE(2), H3SHELL_PIPE(3), H4READ(4), H5FORMAT_VERIFY(5), H6INPUT(6), H7OUTPUT(7), H8SEND(8), CLEANUP(9) }
    enum class Reason(val code: Long) { UNKNOWN(0), CANCELLED(1), FORMAT_MISSING(2), FORMAT_MISMATCH(3), PIPE_EOF(4), TIMEOUT(5), UNSUPPORTED(6), OWNER(7), FORMAT_TYPE(8), CSD_MISMATCH(9), CODEC_UNSUPPORTED(10), INPUT_SIZE(11), OUTPUT_SIZE(12), NEGATIVE_PRIMING(13), UNMATCHED_PTS(14), ENCODER_AGE(15), ENCODER_DELAY(16), DECODER_AGE(17), DECODER_DELAY(18), TRACK_BUFFER(19), DECODED_PCM(20), DECODER_PTS(21), CONFIG_NOT_READY(22) }
    class FormatFailure(val reason: Reason) : IllegalStateException("AAC_FORMAT_" + reason.name)
    /** Category and class hashes only; neither exception messages nor stack traces enter evidence. */
    fun failure(worker: Long, stage: Stage, e: Exception): LongArray {
        val reason = when (e) {
            is FormatFailure -> e.reason
            is java.io.EOFException -> Reason.PIPE_EOF
            is java.net.SocketTimeoutException -> Reason.TIMEOUT
            is InterruptedException -> Reason.CANCELLED
            else -> when (e.message) {
                "AAC_CANCELLED" -> Reason.CANCELLED
                "AAC_CODEC_OWNER" -> Reason.OWNER
                "UNSUPPORTED_AAC_BITRATE" -> Reason.FORMAT_MISMATCH
                "UNSUPPORTED_AAC_CSD" -> Reason.CSD_MISMATCH
                "UNSUPPORTED_AAC_CODEC" -> Reason.CODEC_UNSUPPORTED
                "UNSUPPORTED_AAC_INPUT_BUFFER" -> Reason.INPUT_SIZE
                "UNSUPPORTED_AAC_OUTPUT_SIZE" -> Reason.OUTPUT_SIZE
                "UNSUPPORTED_AAC_PRIMING_PTS" -> Reason.NEGATIVE_PRIMING
                "UNSUPPORTED_AAC_OUTPUT_PTS" -> Reason.UNMATCHED_PTS
                "UNSUPPORTED_AAC_ENCODER_AGE" -> Reason.ENCODER_AGE
                "UNSUPPORTED_AAC_ENCODER_DELAY" -> Reason.ENCODER_DELAY
                "UNSUPPORTED_AAC_DECODER_AGE" -> Reason.DECODER_AGE
                "UNSUPPORTED_AAC_DECODER_DELAY" -> Reason.DECODER_DELAY
                "UNSUPPORTED_AAC_TRACK_BUFFER" -> Reason.TRACK_BUFFER
                "UNSUPPORTED_AAC_DECODED_PCM" -> Reason.DECODED_PCM
                "UNSUPPORTED_AAC_DECODER_PTS" -> Reason.DECODER_PTS
                "UNSUPPORTED_AAC_CONFIG_NOT_READY" -> Reason.CONFIG_NOT_READY
                else -> Reason.UNKNOWN
            }
        }
        val category = when(e) {
            is SecurityException -> 1L
            is java.io.IOException -> 2L
            is IllegalArgumentException -> 3L
            is IllegalStateException -> 4L
            is InterruptedException -> 5L
            else -> 0L
        }
        return longArrayOf(worker, stage.code, reason.code, category, e.javaClass.name.hashCode().toLong(), (e.cause?.javaClass?.name?.hashCode() ?: 0).toLong())
    }
    /** Inlined fixed pieces: no list, row array, iterator or vararg on the producer. */
    inline fun emit(code: Long, sequence: Long, values: LongArray,
                    row: (Long, Long, Long, Long, Long, Long, Long) -> Unit) {
        require(sequence >= 0 && values.size in 1..12)
        var offset = 0
        while (offset < values.size) {
            row(code, sequence, (offset / 4).toLong(), values[offset],
                if (offset + 1 < values.size) values[offset + 1] else 0,
                if (offset + 2 < values.size) values[offset + 2] else 0,
                if (offset + 3 < values.size) values[offset + 3] else 0)
            offset += 4
        }
    }
    fun rows(name: String, sequence: Long, values: LongArray): List<LongArray> {
        val event = requireNotNull(events[name])
        require(sequence >= 0 && values.size == event.words)
        return (0 until (values.size + 3) / 4).map { part ->
            longArrayOf(event.code, sequence, part.toLong(),
                values.getOrElse(part * 4) { 0 }, values.getOrElse(part * 4 + 1) { 0 },
                values.getOrElse(part * 4 + 2) { 0 }, values.getOrElse(part * 4 + 3) { 0 })
        }
    }
}
