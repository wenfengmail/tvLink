package dev.tvlink.phone

/** Capability selection is independent of optional Debug evidence. Never falls back on rejection. */
internal object CapturePathPolicy {
    data class Selection(val gpu: Boolean, val diagnostics: Boolean)

    fun select(debug: Boolean, explicitGpu: Boolean, paired: Boolean, loopback: Boolean,
               context: Boolean, authorized: Boolean, nativeSource: Boolean): Selection {
        check(!nativeSource || (debug && !loopback)) { "Native source requires Debug qualification" }
        val gpu = paired && !loopback && (!nativeSource || (debug && explicitGpu))
        if (gpu) {
            check(context) { "GPU capture context unavailable" }
            check(authorized) { "GPU capture authorization unavailable" }
        }
        return Selection(gpu, gpu && debug && explicitGpu)
    }

    /** Disabled evidence never calls its factory; evidence failures do not own runtime state. */
    fun <T> optionalDiagnostics(enabled: Boolean, create: () -> T): T? =
        if (enabled) runCatching(create).getOrNull() else null
}
