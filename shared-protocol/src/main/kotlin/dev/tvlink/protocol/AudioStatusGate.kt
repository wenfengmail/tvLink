package dev.tvlink.protocol

/** A failure is sticky within one request/generation, including late remote callbacks. */
class AudioStatusGate {
    private var key: Pair<Long,Long>? = null
    private var value: String? = null
    @Synchronized fun accept(request: Long, generation: Long, text: String): Boolean {
        val next=request to generation
        if (key != null && (request < key!!.first || (request == key!!.first && generation < key!!.second))) return false
        if(key != next) { key=next;value=null }
        if(value == text || value?.let(::terminal) == true) return false
        value=text
        return true
    }
    @Synchronized fun matches(request: Long, generation: Long, text: String) = key == (request to generation) && value == text
    companion object { fun terminal(text: String) = text.startsWith("FAILED") || text.startsWith("UNSUPPORTED") || text.startsWith("OFF") }
}

/** Control status is legacy ASCII only in INITIAL generation 1. Later packets carry their
 * original full binding; receive-time ownership never supplies a missing generation. */
object AudioStatusPacket {
    fun encode(binding: MediaBinding, text: String): ByteArray {
        require(text.matches(Regex("[A-Za-z0-9_]{1,128}")))
        val bytes = text.toByteArray(Charsets.US_ASCII)
        return if (binding.generation == 1L && binding.cause == MediaBinding.Cause.INITIAL) bytes else binding.withPayload(bytes)
    }
    fun parse(bytes: ByteArray, expected: MediaBinding): String {
        val textBytes = if (expected.generation == 1L && expected.cause == MediaBinding.Cause.INITIAL) bytes else {
            require(bytes.size in (MediaBinding.SIZE + 1)..(MediaBinding.SIZE + 128))
            require(MediaBinding.parse(bytes.copyOfRange(0, MediaBinding.SIZE)) == expected)
            bytes.copyOfRange(MediaBinding.SIZE, bytes.size)
        }
        val text = textBytes.toString(Charsets.US_ASCII)
        require(text.matches(Regex("[A-Za-z0-9_]{1,128}")))
        return text
    }
}
