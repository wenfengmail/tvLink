package dev.tvlink.diagnostics

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import dev.tvlink.protocol.AacJournalSchema
import dev.tvlink.protocol.AacFormat
import java.io.Closeable
import java.nio.ByteBuffer

/** All methods, including release, belong to one audio worker. No capture or global recording API. */
internal class AacCodecOwner private constructor(private val codec: MediaCodec, private val encoder: Boolean) : Closeable {
    private val owner = Thread.currentThread()
    private var closed = false
    private val info = MediaCodec.BufferInfo()
    val name: String get() = codec.name
    val softwareKind: Int get() = if (android.os.Build.VERSION.SDK_INT < 29) 0 else if (codec.codecInfo.isSoftwareOnly) 1 else if (codec.codecInfo.isHardwareAccelerated) 2 else 3
    /** Presence 0=absent, 1=readable, 2=present but wrong type. Missing values are -1; bad reads -2.
     * Phase 1=initial encoder output, 2=changed encoder output, 3=changed decoder output.
     * Field 1=mime code (1=AAC,2=raw,3=other),2=rate,3=channels,4=profile,5=bitrate,
     * 6=CSD length,7/8=CSD first/second byte,9=encoder delay,10=encoder padding. */
    fun observeOutput(phase: Long, emit: (String, LongArray) -> Unit) {
        checkOwner()
        try { observeFormat(codec.outputFormat, phase, emit) }
        catch (e: Exception) {
            val failure = AacJournalSchema.failure(if(encoder) 1 else 5, AacJournalSchema.Stage.H2CODEC_CREATE, e)
            emit("format_query_failure", longArrayOf(phase, failure[3], failure[4], failure[5]))
        }
    }
    fun input(bytes: ByteArray, ptsUs: Long): Boolean {
        checkOwner()
        val index = codec.dequeueInputBuffer(0)
        if (index < 0) return false
        val buffer = checkNotNull(codec.getInputBuffer(index)); buffer.clear()
        check(buffer.remaining() >= bytes.size) { "UNSUPPORTED_AAC_INPUT_BUFFER" }
        buffer.put(bytes); codec.queueInputBuffer(index, 0, bytes.size, ptsUs, 0); return true
    }
    fun drain(format: (MediaFormat) -> Unit, output: (Long, Int, ByteArray) -> Unit, rawOutput: (Long, Int, Int) -> Unit = { _, _, _ -> }): Boolean {
        checkOwner()
        val index = codec.dequeueOutputBuffer(info, 0)
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { format(codec.outputFormat); return true }
        if (index < 0) return false
        try {
            rawOutput(info.presentationTimeUs, info.flags, info.size)
            check(info.size in 0..(if (encoder) AacFormat.MAX_AU_BYTES else AacFormat.PCM_BYTES * 2)) { "UNSUPPORTED_AAC_OUTPUT_SIZE" }
            val buffer = checkNotNull(codec.getOutputBuffer(index)).duplicate()
            buffer.position(info.offset); buffer.limit(info.offset + info.size)
            val data = ByteArray(info.size); buffer.get(data)
            try { output(info.presentationTimeUs, info.flags, data) } finally { data.fill(0) }
        } finally { codec.releaseOutputBuffer(index, false) }
        return true
    }
    private fun checkOwner() { check(Thread.currentThread() === owner && !closed) { "AAC_CODEC_OWNER" } }
    override fun close() {
        checkOwner(); closed = true
        try { codec.stop() } finally { codec.release() }
    }
    companion object {
        private const val MIME = "audio/mp4a-latm"
        fun encoder(): AacCodecOwner = create(true)
        fun decoder(): AacCodecOwner = create(false)
        private fun create(encode: Boolean): AacCodecOwner {
            val format = MediaFormat.createAudioFormat(MIME, AacFormat.RATE, AacFormat.CHANNELS)
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            if (encode) format.setInteger(MediaFormat.KEY_BIT_RATE, AacFormat.BITRATE)
            else format.setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(0x11, 0x90.toByte())))
            val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter {
                it.isEncoder == encode && it.supportedTypes.any { type -> type.equals(MIME, true) }
            }.sortedBy { if (android.os.Build.VERSION.SDK_INT >= 29) it.isSoftwareOnly else it.name.startsWith("OMX.google.") || it.name.startsWith("c2.android.") }
            var failure: Exception? = null
            for (candidate in candidates) {
                var codec: MediaCodec? = null
                try {
                    if (!candidate.getCapabilitiesForType(MIME).isFormatSupported(format)) continue
                    codec = MediaCodec.createByCodecName(candidate.name)
                    codec.configure(format, null, null, if (encode) MediaCodec.CONFIGURE_FLAG_ENCODE else 0)
                    codec.start(); return AacCodecOwner(codec, encode)
                } catch (e: Exception) { failure = e; runCatching { codec?.release() } }
            }
            throw IllegalStateException("UNSUPPORTED_AAC_CODEC", failure)
        }
        fun observeFormat(format: MediaFormat, phase: Long, emit: (String, LongArray) -> Unit) {
            fun field(id: Long, key: String, read: () -> Long) {
                val present = format.containsKey(key)
                val value = if (!present) -1L else runCatching(read).getOrDefault(-2L)
                emit("format_field", longArrayOf(phase, id, if(!present) 0 else if(value == -2L) 2 else 1, value))
            }
            field(1, MediaFormat.KEY_MIME) { when(format.getString(MediaFormat.KEY_MIME)) { MIME -> 1; "audio/raw" -> 2; else -> 3 } }
            listOf(MediaFormat.KEY_SAMPLE_RATE, MediaFormat.KEY_CHANNEL_COUNT, MediaFormat.KEY_AAC_PROFILE, MediaFormat.KEY_BIT_RATE).forEachIndexed { index, key ->
                field(index + 2L, key) { format.getInteger(key).toLong() }
            }
            field(6, "csd-0") { checkNotNull(format.getByteBuffer("csd-0")).remaining().toLong() }
            for (index in 0..1) field(index + 7L, "csd-0") {
                val b = checkNotNull(format.getByteBuffer("csd-0")).duplicate()
                if (b.remaining() <= index) -2L else (b.get(b.position() + index).toLong() and 255)
            }
            field(9, MediaFormat.KEY_ENCODER_DELAY) { format.getInteger(MediaFormat.KEY_ENCODER_DELAY).toLong() }
            field(10, MediaFormat.KEY_ENCODER_PADDING) { format.getInteger(MediaFormat.KEY_ENCODER_PADDING).toLong() }
        }
        fun verifyEncoded(format: MediaFormat): ByteArray {
            val fields = mutableMapOf<String, Any?>()
            fun read(key: String, value: () -> Any?) {
                if (format.containsKey(key)) {
                    fields[key] = try { value() } catch (e: AacJournalSchema.FormatFailure) { throw e } catch (e: Exception) {
                        throw AacJournalSchema.FormatFailure(AacJournalSchema.Reason.FORMAT_TYPE)
                    }
                }
            }
            read(MediaFormat.KEY_MIME) { format.getString(MediaFormat.KEY_MIME) }
            for (key in listOf(MediaFormat.KEY_SAMPLE_RATE, MediaFormat.KEY_CHANNEL_COUNT,
                MediaFormat.KEY_BIT_RATE, MediaFormat.KEY_AAC_PROFILE)) read(key) { format.getInteger(key) }
            read("csd-0") {
                val buffer = checkNotNull(format.getByteBuffer("csd-0")).duplicate()
                // Bound the copy before allocation; the only supported actual ASC is two bytes.
                if (buffer.remaining() != 2) throw AacJournalSchema.FormatFailure(AacJournalSchema.Reason.CSD_MISMATCH)
                ByteArray(2).also { buffer.get(it) }
            }
            return dev.tvlink.protocol.AacEncodedFormatFacts.verify(fields)
        }
        fun verifyDecoded(format: MediaFormat) {
            check(format.getString(MediaFormat.KEY_MIME) == "audio/raw")
            check(format.getInteger(MediaFormat.KEY_SAMPLE_RATE) == AacFormat.RATE && format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == AacFormat.CHANNELS)
            check(!format.containsKey(MediaFormat.KEY_PCM_ENCODING) || format.getInteger(MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_16BIT)
        }
    }
}
