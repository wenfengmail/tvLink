package dev.tvlink.protocol

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.locks.LockSupport

/** Independent PROBE-014 budget; shares only the public record format and the existing secure writer. */
object WiredBytes {
    const val PROFILE = "wired-bytes-1"
    const val PATH = "probe014/$PROFILE"
    const val HZ = 60
    const val NS = 1_000_000_000L
    const val SPAN_NS = 15 * NS
    const val SLOTS = 15 * HZ
    const val BYTES = 15_000_000L
    const val WRITE_NS = 750_000_000L

    enum class Direction(val id: Long, val phoneSends: Boolean, val directory: String) {
        FORWARD(1, true, "forward"), REVERSE(2, false, "reverse");

        fun message(type: SecureLink.Type) = SecureLink.Message(type, id, byteArrayOf(1))
        fun matches(message: SecureLink.Message, type: SecureLink.Type) =
            message.type == type && message.request == id && message.bytes.contentEquals(byteArrayOf(1))
    }

    /** There is no network path to choosing the profile: only a locally selected peer may offer. */
    class Gate(private val selected: Direction) {
        private enum class Phase { SELECTED, MUTUAL, CLAIMED, ACTIVE, TERMINAL }
        private var phase = Phase.SELECTED

        fun mutual(authenticated: Boolean, wired: Boolean, hello: SecureLink.Message): Boolean {
            if (phase != Phase.SELECTED || !authenticated || !wired || !selected.matches(hello, SecureLink.Type.WIRED_BYTES_HELLO)) return false
            phase = Phase.MUTUAL
            return true
        }

        fun claim(wired: Boolean, persist: () -> Boolean): Boolean {
            if (phase != Phase.MUTUAL || !wired || !persist()) return false
            phase = Phase.CLAIMED
            return true
        }

        fun begin(peerReady: Boolean): Boolean {
            if (phase != Phase.CLAIMED || !peerReady) return false
            phase = Phase.ACTIVE
            return true
        }

        fun stop() { phase = Phase.TERMINAL }
    }

    /** The exclusive directory itself consumes the slot, including a crash before writing the marker. */
    class Quota(files: File) {
        val root = File(files, PATH)
        fun directory(direction: Direction) = File(root, direction.directory)

        fun available(direction: Direction): Boolean = !directory(direction).exists() &&
            (direction == Direction.FORWARD || directory(Direction.FORWARD).let { previous ->
                File(previous, "journal-v1.jsonl").isFile && runCatching {
                    File(previous, "closed-v1").readText(Charsets.US_ASCII) == "socket_closed=1\n"
                }.getOrDefault(false)
            })

        fun claim(direction: Direction): File? {
            if (!available(direction) || (!root.isDirectory && !root.mkdirs() && !root.isDirectory)) return null
            return directory(direction).takeIf(File::mkdir)
        }

        fun seal(file: File, text: String) {
            check(file.createNewFile())
            FileOutputStream(file).use { output ->
                output.write(text.toByteArray(Charsets.US_ASCII))
                output.fd.sync()
            }
        }
    }

    class Pacer(private val start: Long) {
        private var lastSlot = 0
        private var lastStart = 0L

        /** Floor to the current slot; after a stall there is no backlog to catch up. */
        fun next(now: () -> Long = System::nanoTime, wait: (Long) -> Unit = { LockSupport.parkNanos(it) }): Int? {
            while (!Thread.currentThread().isInterrupted && lastSlot < SLOTS) {
                val time = now()
                val elapsed = time - start
                if (elapsed >= SPAN_NS) return null
                if (elapsed < 0) { wait(-elapsed); continue }
                val slot = (elapsed * HZ / NS).toInt() + 1
                val nextEdge = start + (lastSlot * NS + HZ - 1) / HZ
                val earliest = if (lastSlot == 0) start else maxOf(nextEdge, lastStart + NS / HZ - 1_000_000)
                if (slot > lastSlot && time >= earliest) {
                    lastSlot = slot
                    lastStart = time
                    return slot
                }
                wait((earliest - time).coerceAtLeast(1))
            }
            return null
        }

        fun current(slot: Int, now: Long): Boolean = slot in 1..SLOTS &&
            now - start in 0 until SPAN_NS && (now - start) * HZ / NS + 1 == slot.toLong()
    }

    data class Counts(val records: Int, val bytes: Long) {
        val full get() = records == SLOTS && bytes == BYTES
        fun encode(): ByteArray = ByteBuffer.allocate(12).putInt(records).putLong(bytes).array()
    }

    class Verifier(private val owner: Any, private val direction: Direction) {
        private val contents = DiagnosticLoad.Verifier(owner, direction.id)
        val counts get() = Counts(contents.count, contents.bytes)
        val lastSlot get() = contents.lastSlot

        fun accept(link: Any, message: SecureLink.Message): Boolean {
            if (message.type != SecureLink.Type.WIRED_BYTES_DATA || slot(message.bytes) !in 1..SLOTS) return false
            return contents.receive(link, message.request, message.bytes)
        }

        fun stop() = contents.stop()
    }

    fun slot(bytes: ByteArray): Int = if (bytes.size < Int.SIZE_BYTES) -1 else ByteBuffer.wrap(bytes).int
}
