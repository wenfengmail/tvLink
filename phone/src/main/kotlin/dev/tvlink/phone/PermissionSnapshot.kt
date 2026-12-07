package dev.tvlink.phone

internal enum class PermissionSnapshot {
    OFFLINE, UNSUPPORTED_VERSION, NOT_AUTHORIZED, AUTHORIZED_SHELL, UNSUPPORTED_UID;

    companion object {
        fun from(online: Boolean, version: Int?, granted: Boolean, uid: Int?): PermissionSnapshot = when {
            !online -> OFFLINE
            version == null || version < 11 -> UNSUPPORTED_VERSION
            !granted -> NOT_AUTHORIZED
            uid == 2000 -> AUTHORIZED_SHELL
            else -> UNSUPPORTED_UID
        }
    }
}
