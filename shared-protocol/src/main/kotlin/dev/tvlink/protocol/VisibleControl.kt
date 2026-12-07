package dev.tvlink.protocol

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest

/** Two named PROBE-016 slots, each single-use. Neither selects a network or authenticates a peer. */
object VisibleControl {
    const val SCOPE = "main-approved-scope"
    const val PATH = "probe016/visible-control-1"
    const val EXTRA = "dev.tvlink.PROBE016_SELECTION"
    const val POSTFIX_SCOPE = "main-approved-postfix"
    const val POSTFIX_PATH = "probe016/visible-control-postfix-1"
    const val POSTFIX_EXTRA = "dev.tvlink.PROBE016_POSTFIX_SELECTION"
    const val FIX_EXTRA = "dev.tvlink.PROBE016_POSTFIX_FIX_ID"
    const val FIX_ID = "UI-R3-091f4ad9ab27017e6f775d93ce8fd7997daa53c539e3704f1e395fc43fb008f4"
    const val OLD_SELECTION = "289f81202d9c4c409886eae08d547f30"
    const val OLD_SESSION = "C577CEB9AD219A14"
    private val positiveMs = Regex("[1-9][0-9]{0,15}")

    /** Immutable digest expectations only; directory, identity and lifetime checks remain fixed. */
    internal data class ExpectedHashes(val phoneRoute: String, val tvRoute: String, val phoneTerminal: String,
                                       val tvTerminal: String)
    private val lastEndedHashes = ExpectedHashes(
        "52945566ff2b5fd84f4851b69267ed519d2599b2288a1d6b0914825bdbe871ad",
        "45a5a59c9a190161e9bcefb645cfde9a90e069c036eeb49c9025436183e02355",
        "125ab1c03c682dd5047be4a6f37169001b2e7270b9420595c80f56278f8f7674",
        "22b014cd7b3dddb9d4f80bfdc567510b72f80c1ca2175e057f12d1c38bcac3d2")
    private val crashedR4Hashes = ExpectedHashes(
        "3e94ab4c0673f874f886e7181c5fe79f83cc7da16df16b0600d2d26bda5bf2ab",
        "191cadf4bd0ddf4a6624a08dcfb05b3aa7c9497699f964e5e9d9968d0c60f69c",
        "bb8f62b1744c00260aefbee11d540dfc4df74e39c53b385542471c68877856ec", "")

    data class Entry(val selection: String, val postfix: Boolean, val fix: String? = null, val qualified: Boolean = false,
                     val qualifiedScope: String = PublicClock.SCOPE)

    fun entry(extras: Set<String>, read: (String) -> String?): Entry? {
        val legacy = EXTRA in extras
        val postfix = POSTFIX_EXTRA in extras
        val fix = FIX_EXTRA in extras
        val qualified = PublicClock.scopesByExtra.filterKeys { it in extras }
        val stallFix = PublicClock.STALLFIX_FIX_EXTRA in extras
        return when {
            qualified.isNotEmpty() -> if (!legacy && !postfix && !fix && qualified.size == 1) {
                val (key, scope) = qualified.entries.single()
                if (stallFix != (scope == PublicClock.STALLFIX_SCOPE)) Entry("", true)
                else Entry(read(key).orEmpty(), false, if (stallFix) read(PublicClock.STALLFIX_FIX_EXTRA) else null,
                    qualified = true, qualifiedScope = scope)
            } else Entry("", true)
            stallFix -> Entry("", true)
            legacy && !postfix && !fix -> Entry(read(EXTRA).orEmpty(), false)
            !legacy && postfix && fix -> Entry(read(POSTFIX_EXTRA).orEmpty(), true, read(FIX_EXTRA))
            legacy || postfix || fix || PublicClock.PEER_HINT_EXTRA in extras -> Entry("", true) // Invalid scoped intent: never fall through to product.
            else -> null
        }
    }
    const val TARGET = "com.phoenix.read"
    const val BUDGET_MS = 90_000L
    val tokenPattern = Regex("[0-9a-f]{32}")
    private val tagPattern = Regex("[0-9A-F]{16}")

    enum class Role(val label: String, val ip: String, val iface: String, val model: String,
                    val device: String, val manufacturer: String, val api: Int) {
        PHONE("phone", "192.168.31.33", "wlan0", "23127PN0CC", "houji", "Xiaomi", 36),
        TV("tv", "192.168.31.232", "eth0", "S905L3AB", "S905L3AB", "Amlogic", 28);

        fun identity(model: String, device: String, manufacturer: String, api: Int) =
            this.model == model && this.device == device && this.manufacturer == manufacturer && this.api == api
    }

    data class Network(val iface: String?, val wifi: Boolean, val ethernet: Boolean, val vpn: Boolean)
    data class Route(val role: Role, val endpoints: WiredSocketRoute.Endpoints, val network: Network,
                     val tag: String, val uid: Int) {
        fun armToken(selection: String) = "$selection ${role.label} $tag $uid ${endpoints.localIp} " +
            "${endpoints.localPort} ${endpoints.peerIp} ${endpoints.peerPort}"
    }

    fun prove(role: Role, endpoint: WiredSocketRoute.Endpoints?, networks: List<Network>?, tag: String, uid: Int,
              qualified: PublicClock.Binding? = null): Route? {
        val peer = if (role == Role.PHONE) Role.TV else Role.PHONE
        if (endpoint == null || endpoint.localIp != (qualified?.local ?: role.ip) ||
            endpoint.peerIp != (qualified?.peer ?: peer.ip) ||
            endpoint.localPort !in 1..65535 || endpoint.peerPort !in 1..65535 ||
            (if (role == Role.PHONE) endpoint.peerPort else endpoint.localPort) != SecureLink.PORT ||
            uid % 100_000 !in 10_000..19_999 || !tagPattern.matches(tag)) return null
        val network = networks?.singleOrNull() ?: return null
        if (network.iface != role.iface || network.vpn || network.wifi != (role == Role.PHONE) ||
            network.ethernet != (role == Role.TV)) return null
        return Route(role, endpoint, network, tag, uid)
    }

    class Slot private constructor(val directory: File, val selection: String, private val deadlineMs: Long,
                                   private val wallEndMs: Long, private val elapsed: () -> Long,
                                   private val wall: () -> Long, val qualified: PublicClock.Binding? = null) {
        private var claimed = false
        private var armed = false
        private var started = false
        private var ended = false

        val postfix: Boolean get() = directory.name == POSTFIX_PATH.substringAfterLast('/')

        @Synchronized fun remainingMs() = qualified?.remaining(elapsed(), wall())
            ?: minOf(deadlineMs - elapsed(), wallEndMs - wall()).coerceIn(0, BUDGET_MS)
        @Synchronized fun live() = !ended && !directory.resolve("cancel").present() &&
            (!(postfix || qualified != null) || !directory.resolve("ended").present()) && remainingMs() > 0

        private fun bindingCurrent() = qualified?.let { directory.realDirectory() &&
            directory.resolve("selection").shortText() == it.row } ?: true

        @Synchronized fun state(now: Long, wallNow: Long, request: Long, ready: Boolean): PublicClock.State {
            val binding = checkNotNull(qualified)
            val terminal = ended || directory.resolve("ended").present() || directory.resolve("cancel").present()
            val live = !terminal && binding.remaining(now, wallNow) > 0 && bindingCurrent()
            return PublicClock.State(live, armed, started, terminal, request, ready)
        }
        @Synchronized fun ready() = live() && armed && !started

        @Synchronized fun pendingArm() = !armed && !started && directory.resolve("approve-arm").present()

        /** Only the current process that entered may consume the arm written after mutual proof. */
        @Synchronized fun arm(expected: String): Boolean {
            if (!live() || !bindingCurrent() || armed || started) return false
            if (directory.resolve("approve-arm").shortText() != expected) return false
            if (!claimed) claimed = directory.resolve("claimed").mkdir()
            if (!claimed) return false
            armed = directory.resolve("armed").mkdir()
            return armed
        }

        @Synchronized fun start(): File? {
            if (!ready() || !bindingCurrent()) return null
            val directory = directory.resolve("media-1")
            started = directory.mkdir()
            return directory.takeIf { started }
        }

        @Synchronized fun end() {
            if (ended) return
            ended = true
            directory.resolve("ended").mkdir()
        }

        companion object {
            fun enterQualified(root: File, role: Role, entry: Entry, elapsed: () -> Long, wall: () -> Long,
                               expectedPeer: String?): Slot? =
                enterQualified(root, role, entry, elapsed, wall, expectedPeer, lastEndedHashes, crashedR4Hashes)

            internal fun enterQualified(root: File, role: Role, entry: Entry, elapsed: () -> Long, wall: () -> Long,
                                        expectedPeer: String?, lastHashes: ExpectedHashes,
                                        crashHashes: ExpectedHashes): Slot? {
                if (!entry.qualified || entry.postfix) return null
                val scope = entry.qualifiedScope
                val dir = root.resolve(PublicClock.path(scope) ?: return null)
                val previousEnded = when (scope) {
                    PublicClock.FOCUS_SCOPE -> qualifiedEnded(root, role, entry.selection)
                    PublicClock.FUNCTIONAL_SCOPE -> unarmedFocusEnded(root, role, entry.selection)
                    PublicClock.FUNCTIONAL_R3_SCOPE -> armedFunctionalEnded(root, role, entry.selection, PublicClock.FUNCTIONAL_SCOPE)
                    PublicClock.STALLFIX_SCOPE -> entry.fix == PublicClock.STALLFIX_FIX_ID && crashedR4Preserved(root, role, entry.selection, crashHashes)
                    PublicClock.SCOPE -> lastEnded(root, role, lastHashes)
                    else -> false
                }
                if (!previousEnded) return null
                if (!dir.parentFile.realDirectory() || !dir.realDirectory() || dir.list()?.toSet() != setOf("selection")) return null
                val row = dir.resolve("selection").shortText() ?: return null
                val binding = PublicClock.parse(row, entry.selection, role, scope) ?: return null
                if (role == Role.PHONE && expectedPeer != binding.peer ||
                    binding.remaining(elapsed(), wall()) == 0L ||
                    binding.wallEnd - wall() !in 1..PublicClock.BUDGET_MS ||
                    binding.elapsedEnd - elapsed() !in 1..PublicClock.BUDGET_MS || !dir.resolve("entered").mkdir()) return null
                return Slot(dir, entry.selection, binding.elapsedEnd, binding.wallEnd, elapsed, wall, binding)
            }

            fun enterPostfix(root: File, role: Role, entry: Entry, elapsed: () -> Long, wall: () -> Long): Slot? {
                if (!entry.postfix || entry.fix != FIX_ID || !tokenPattern.matches(entry.selection) ||
                    entry.selection == OLD_SELECTION || !oldEnded(root, role)) return null
                val dir = root.resolve(POSTFIX_PATH)
                if (!dir.realDirectory() || dir.list()?.toSet() != setOf("selection", "fix-id") ||
                    dir.resolve("fix-id").shortText() != FIX_ID) return null
                val fields = dir.resolve("selection").shortText()?.split(' ') ?: return null
                if (fields.size != 8 || fields.take(4) != listOf(POSTFIX_SCOPE, entry.selection, role.label, role.ip) ||
                    fields.takeLast(2) != listOf(OLD_SELECTION, OLD_SESSION) ||
                    fields.subList(4, 6).any { !positiveMs.matches(it) }) return null
                val wallEnd = fields[4].toLong()
                val end = fields[5].toLong()
                if (wallEnd - wall() !in 1..BUDGET_MS || end - elapsed() !in 1..BUDGET_MS ||
                    !dir.resolve("entered").mkdir()) return null
                return Slot(dir, entry.selection, end, wallEnd, elapsed, wall)
            }

            fun enter(root: File, role: Role, selection: String, elapsed: () -> Long, wall: () -> Long): Slot? {
                val dir = root.resolve(PATH)
                if (!tokenPattern.matches(selection) || !dir.parentFile.realDirectory() || !dir.realDirectory()) return null
                val fields = dir.resolve("selection").shortText()?.split(' ') ?: return null
                if (fields.size != 6 || fields.take(4) != listOf(SCOPE, selection, role.label, role.ip)) return null
                val wallRemaining = (fields[4].toLongOrNull() ?: return null) - wall()
                val end = fields[5].toLongOrNull() ?: return null
                if (wallRemaining !in 1..BUDGET_MS || end - elapsed() !in 1..BUDGET_MS) return null
                if (dir.list()?.toSet() != setOf("selection") || !dir.resolve("entered").mkdir()) return null
                return Slot(dir, selection, end, fields[4].toLong(), elapsed, wall)
            }
        }
    }

    // Exact old authenticated route and terminal bytes independently exported and hashed by Main.
    // Checking these bytes also rejects duplicate JSON keys, partial writes and a different auth session.
    private fun oldEnded(root: File, role: Role): Boolean {
        val dir = root.resolve(PATH)
        if (!dir.parentFile.realDirectory() || !dir.realDirectory()) return false
        val required = setOf("selection", "entered", "ended", "route.json", "terminal.json")
        val markers = if (role == Role.TV) setOf("cancel", "surface-off") else setOf("cancel")
        val entries = dir.list()?.toSet() ?: return false
        if (!entries.containsAll(required) || (entries - required - markers).isNotEmpty()) return false
        if (((entries intersect markers) + setOf("entered", "ended")).any {
            val marker = dir.resolve(it)
            !marker.realDirectory() || marker.list()?.isEmpty() != true
        }) return false
        val fields = dir.resolve("selection").shortText()?.split(' ') ?: return false
        if (fields.size != 6 || fields.take(4) != listOf(SCOPE, OLD_SELECTION, role.label, role.ip) ||
            fields.drop(4).any { !positiveMs.matches(it) }) return false
        val phone = role == Role.PHONE
        val routeTime = if (phone) 787423897L else 15020782L
        if (fields[5].toLong() - routeTime !in 1..BUDGET_MS) return false
        val route = if (phone) "fb21635df0afbdea360b2d682ea0a75fbf82e55ce5b7bd51827b4083b9d66b90"
            else "48353e5c8931f2cc6b26958a8cf2e3b14f73f13c45213897cdca5c24e8a94910"
        val terminal = if (phone) "b6837baeff6b88e3afd98018be5355a31f4565cff128a2c1e92274d5f10b8b3b"
            else "5f17d540f87ee5873ee127f43f211988e3f4cba5f8121517b587aaaeb48aab05"
        return dir.resolve("route.json").matchesHash(route) && dir.resolve("terminal.json").matchesHash(terminal)
    }

    private fun lastEnded(root: File, role: Role, hashes: ExpectedHashes): Boolean {
        val dir = root.resolve(POSTFIX_PATH)
        if (!dir.parentFile.realDirectory() || !dir.realDirectory()) return false
        val required = setOf("selection", "fix-id", "entered", "ended", "route.json", "terminal.json")
        val optional = if (role == Role.TV) setOf("cancel", "surface-off") else setOf("cancel")
        val names = dir.list()?.toSet() ?: return false
        if (!names.containsAll(required) || (names - required - optional).isNotEmpty() ||
            ((names intersect optional) + setOf("entered", "ended")).any {
                val marker = dir.resolve(it)
                !marker.realDirectory() || marker.list()?.isEmpty() != true
            }) return false
        val phone = role == Role.PHONE
        val expiry = if (phone) "1796330876865 796733955" else "1796330877740 24331050"
        val row = "$POSTFIX_SCOPE ${PublicClock.OLD_SELECTION} ${role.label} ${role.ip} $expiry $OLD_SELECTION $OLD_SESSION"
        val route = if (phone) hashes.phoneRoute else hashes.tvRoute
        val terminal = if (phone) hashes.phoneTerminal else hashes.tvTerminal
        return dir.resolve("selection").shortText() == row && dir.resolve("fix-id").shortText() == FIX_ID &&
            dir.resolve("route.json").matchesHash(route) && dir.resolve("terminal.json").matchesHash(terminal)
    }

    // R1 also checks the previous slot's exact bytes on the host. No historical digest in the new APK.
    private fun qualifiedEnded(root: File, role: Role, selection: String): Boolean {
        val dir = root.resolve(PublicClock.PATH)
        if (!dir.parentFile.realDirectory() || !dir.realDirectory()) return false
        val markers = setOf("entered", "claimed", "armed", "ended") +
            (if (role == Role.TV) "surface-off" else "cancel")
        val required = markers + setOf("selection", "approve-arm", "route.json", "terminal.json")
        if (dir.list()?.toSet() != required || markers.any {
                val marker = dir.resolve(it)
                !marker.realDirectory() || marker.list()?.isEmpty() != true
            }) return false
        val row = dir.resolve("selection").shortText() ?: return false
        val previous = row.split(' ').getOrNull(1) ?: return false
        return previous != selection && PublicClock.parse(row, previous, role) != null &&
            (required - markers - "selection").all {
                val file = dir.resolve(it)
                Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() in 1..1024
            }
    }

    // R2 requires the prior R1 to have ended before arm. The reviewed host verifies receipt bytes.
    private fun unarmedFocusEnded(root: File, role: Role, selection: String): Boolean {
        val dir = root.resolve(PublicClock.path(PublicClock.FOCUS_SCOPE)!!)
        if (!dir.parentFile.realDirectory() || !dir.realDirectory()) return false
        val names = dir.list()?.toSet() ?: return false
        val required = setOf("selection", "route.json", "terminal.json", "entered", "ended")
        val optional = if (role == Role.TV) setOf("surface-off", "cancel") else setOf("cancel")
        if (!names.containsAll(required) || (names - required - optional).isNotEmpty() ||
            ((names intersect optional) + setOf("entered", "ended")).any {
                val marker = dir.resolve(it)
                !marker.realDirectory() || marker.list()?.isEmpty() != true
            }) return false
        val row = dir.resolve("selection").shortText() ?: return false
        val previous = row.split(' ').getOrNull(1) ?: return false
        return previous != selection && PublicClock.parse(row, previous, role, PublicClock.FOCUS_SCOPE) != null &&
            listOf("route.json", "terminal.json").all {
                val file = dir.resolve(it)
                Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() in 1..1024
            }
    }

    // Only this reviewed crash: the host must independently prove process/resource absence before any update.
    // Recheck the immutable own files on normal Debug entry. No receipt is produced for the dead process.
    private fun crashedR4Preserved(root: File, role: Role, selection: String, hashes: ExpectedHashes): Boolean {
        val old = "d8e8ca73c230b0a34c0bec7919a3869b"
        val scope = PublicClock.FUNCTIONAL_R4_SCOPE
        val dir = root.resolve(PublicClock.path(scope)!!)
        val phone = role == Role.PHONE
        val dirs = setOf("entered", "claimed", "armed") + if (phone) setOf("ended") else setOf("cancel", "media-1")
        val files = setOf("selection", "approve-arm", "route.json") +
            if (phone) setOf("terminal.json") else setOf("clock.status", "wall.json")
        if (selection == old || !root.realDirectory() || !dir.parentFile.realDirectory() || !dir.realDirectory() ||
            dir.list()?.toSet() != dirs + files || dirs.any {
                val marker = dir.resolve(it)
                !marker.realDirectory() || marker.list()?.isEmpty() != true
            } || files.any {
                val file = dir.resolve(it)
                !Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || file.length() !in 1..1024
            }) return false
        val row = dir.resolve("selection").shortText() ?: return false
        val binding = PublicClock.parse(row, old, role, scope) ?: return false
        if (binding.local != role.ip || binding.peer != Role.entries.single { it != role }.ip) return false
        val route = if (phone) hashes.phoneRoute else hashes.tvRoute
        return dir.resolve("route.json").matchesHash(route) && (!phone ||
            dir.resolve("terminal.json").matchesHash(hashes.phoneTerminal))
    }

    // The previous functional scope ended after arm, without launching. The host binds its original hashes.
    private fun armedFunctionalEnded(root: File, role: Role, selection: String, scope: String): Boolean {
        val dir = root.resolve(PublicClock.path(scope)!!)
        if (!root.realDirectory() || !dir.parentFile.realDirectory() || !dir.realDirectory()) return false
        val names = dir.list()?.toSet() ?: return false
        val requiredDirs = setOf("entered", "claimed", "armed", "ended")
        val optionalDirs = if (role == Role.TV) setOf("cancel", "surface-off") else setOf("cancel")
        val requiredFiles = setOf("selection", "approve-arm", "route.json", "terminal.json") +
            (if (role == Role.TV) setOf("wall.json") else emptySet())
        val optionalFiles = setOf("clock.query", "clock.status")
        if (!names.containsAll(requiredDirs + requiredFiles) ||
            (names - requiredDirs - requiredFiles - optionalDirs - optionalFiles).isNotEmpty() ||
            (requiredDirs + (names intersect optionalDirs)).any {
                val marker = dir.resolve(it)
                !marker.realDirectory() || marker.list()?.isEmpty() != true
            } || (requiredFiles + (names intersect optionalFiles)).any {
                val file = dir.resolve(it)
                !Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || file.length() !in 1..1024
            }) return false
        val row = dir.resolve("selection").shortText() ?: return false
        val previous = row.split(' ').getOrNull(1) ?: return false
        return previous != selection && PublicClock.parse(row, previous, role, scope) != null
    }

    private fun File.matchesHash(expected: String): Boolean = runCatching {
        Files.isRegularFile(toPath(), NOFOLLOW_LINKS) && length() in 1..1024 &&
            MessageDigest.getInstance("SHA-256").digest(readBytes()).joinToString("") { "%02x".format(it) } == expected
    }.getOrDefault(false)

    private fun File.shortText(): String? = runCatching {
        takeIf { Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) && it.length() in 1..256 }
            ?.readText(Charsets.US_ASCII)?.removeSuffix("\n")
    }.getOrNull()

    private fun File.present() = Files.exists(toPath(), NOFOLLOW_LINKS)
    private fun File.realDirectory() = Files.isDirectory(toPath(), NOFOLLOW_LINKS)
}
