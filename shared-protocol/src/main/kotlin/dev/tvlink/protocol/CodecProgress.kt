package dev.tvlink.protocol

/** Keep capability claims and actual lifecycle observations independent. */
data class CodecProgress(
    val advertised: Boolean?,
    val stage: Stage = Stage.NOT_CONFIGURED,
) {
    enum class Stage { NOT_CONFIGURED, CONFIGURED, STARTED, FRAME_CALLBACK }

    fun configured() = advance(Stage.NOT_CONFIGURED, Stage.CONFIGURED)
    fun started() = advance(Stage.CONFIGURED, Stage.STARTED)
    fun frame() = advance(Stage.STARTED, Stage.FRAME_CALLBACK)

    private fun advance(expected: Stage, next: Stage): CodecProgress =
        if (stage == expected) copy(stage = next) else this
}
