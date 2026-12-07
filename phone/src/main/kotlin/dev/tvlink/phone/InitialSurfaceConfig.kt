package dev.tvlink.phone

/** Configures an initial Surface before building; ownership stays with the startup transaction. */
internal fun <S : Any, C> initialSurfaceConfig(
    surface: S?,
    isValid: (S) -> Boolean,
    setSurface: (S) -> Unit,
    build: () -> C,
): C {
    if (surface != null) {
        check(isValid(surface)) { "Invalid initial Surface" }
        setSurface(surface)
    }
    return build()
}
