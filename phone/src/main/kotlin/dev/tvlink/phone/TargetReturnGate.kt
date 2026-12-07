package dev.tvlink.phone

/** Serializes the final authenticated notification with acceptance of the next target. */
internal class TargetReturnGate {
    @Synchronized fun launch(accept: () -> Unit) = accept()

    @Synchronized fun complete(clear: () -> Boolean, write: () -> Unit, publish: () -> Unit) {
        if (!clear()) return
        write()
        publish()
    }
}
