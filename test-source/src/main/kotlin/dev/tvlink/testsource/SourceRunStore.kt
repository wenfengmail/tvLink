package dev.tvlink.testsource

import java.io.File
import java.util.UUID

/** Fresh private evidence per attempt. Legacy source008/run-1 and run-2 are untouched. */
internal object SourceRunStore {
    data class Run(val directory: File, val number: Long)

    fun create(files: File, newId: () -> String = { UUID.randomUUID().toString() }): Run {
        val root = File(files, "source-link001")
        check(root.isDirectory || root.mkdir())
        val id = newId()
        require(Regex("[a-f0-9-]{36}").matches(id))
        val number = UUID.fromString(id).mostSignificantBits and Long.MAX_VALUE
        val directory = File(root, "run-$id")
        check(directory.mkdir()) { "Evidence directory collision" }
        // Visible run number is supplementary; the UUID directory is the evidence identity.
        return Run(directory, number)
    }
}

/** Only a unique, successful native hardware post contributes to the source denominator. */
internal class SourcePosts {
    private var last = -1L
    var valid = 0L
        private set
    fun accept(slot: Long, hardware: Boolean, width: Int, height: Int, posted: Boolean): Boolean {
        if (slot !in 0..107_999 || slot <= last || !hardware || width != 1920 || height != 1080 || !posted) return false
        last = slot
        valid++
        return true
    }
}
