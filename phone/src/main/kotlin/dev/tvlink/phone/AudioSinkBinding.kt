package dev.tvlink.phone

/** Values come only from the real Context/PackageManager and this capture's registered policy/mix. */
internal object AudioSinkBinding {
    fun validateIdentity(processUid: Int, attributionUid: Int, attributionPackage: String?, packageUid: Int,
                         contextPackage: String, opPackage: String) {
        check(processUid == 2000 && attributionUid == processUid && packageUid == processUid &&
            attributionPackage == "com.android.shell" && contextPackage == attributionPackage && opPackage == attributionPackage) {
            "UNSUPPORTED_SHELL_ATTRIBUTION"
        }
    }
    fun addressTag(policyRegistration: String?, mixRegistration: String?): String {
        check(!policyRegistration.isNullOrBlank() && !mixRegistration.isNullOrBlank() &&
            mixRegistration.startsWith(policyRegistration + "mixp:") &&
            mixRegistration.removePrefix(policyRegistration + "mixp:").let { it.isNotEmpty() && it.all(Char::isDigit) }) {
            "UNSUPPORTED_REGISTERED_MIX_ADDRESS"
        }
        return "addr=$mixRegistration"
    }
}
