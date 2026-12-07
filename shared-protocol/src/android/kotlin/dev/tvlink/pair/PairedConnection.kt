package dev.tvlink.pair

import dev.tvlink.protocol.SecureLink
import java.net.Socket

/** Process-local, one-use handoff. No key or capability is put in an Intent. */
object PairedConnection {
    data class Connection(val socket: Socket, val link: SecureLink)
    private var pending: Connection? = null
    @Synchronized fun put(socket: Socket, result: PairEnrollment.EnrollmentResult) {
        check(pending == null) { "session_busy" }
        pending = Connection(socket, SecureLink.wrapWithKeys(socket,result.sendKey,result.receiveKey,result.sessionId))
        result.sendKey.fill(0); result.receiveKey.fill(0); result.ecdhSecret.fill(0)
    }
    @Synchronized fun take(): Connection? = pending.also { pending = null }
    @Synchronized fun clear() { pending?.link?.close(); pending = null }
}

/** Whitelisted storage errors only; never expose parser or peer payload text. */
fun pairStorageError(error: Throwable): String = when(error.message) {
    "identity_key_missing", "trust_key_missing" -> "配对密钥丢失，已有记录不可用"
    "trust_record_invalid" -> "配对记录损坏，无法安全连接"
    "trust_commit_failed" -> "配对记录保存失败，请重试"
    else -> "连接或配对记录不可用，请重试"
}
