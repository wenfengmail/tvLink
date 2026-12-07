package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class VisibleControlPostfixTest {
    @get:Rule val tmp = TemporaryFolder()
    private val phone = VisibleControl.Role.PHONE
    private val tv = VisibleControl.Role.TV
    private val token = "a".repeat(32)
    private val fix = VisibleControl.FIX_ID
    private val entry = VisibleControl.Entry(token, true, fix)
    private var elapsed = 800_000_000L
    private var wall = 1_796_322_000_000L

    private fun old(root: File, role: VisibleControl.Role): File {
        val phoneRole = role == phone
        val routeTime = if (phoneRole) 787423897 else 15020782
        val terminalTime = if (phoneRole) 787426650 else 15023504
        val reason = if (phoneRole) "expired_or_cancelled" else "session_failure"
        val peer = if (phoneRole) tv else phone
        val uid = if (phoneRole) 10456 else 10035
        val localPort = if (phoneRole) 33836 else 47259
        val peerPort = if (phoneRole) 47259 else 33836
        val dir = root.resolve(VisibleControl.PATH).apply { check(mkdirs()) }
        with(VisibleControl) {
            dir.resolve("selection").writeText("$SCOPE $OLD_SELECTION ${role.label} ${role.ip} 1796321650000 ${routeTime + 40000}\n")
            dir.resolve("route.json").writeText("""{"schema":1,"selection":"$OLD_SELECTION","role":"${role.label}","session":"$OLD_SESSION","uid":$uid,"elapsed_ms":$routeTime,"status":"verified","interface":"${role.iface}","wifi":$phoneRole,"ethernet":${!phoneRole},"vpn":false,"local_ip":"${role.ip}","local_port":$localPort,"peer_ip":"${peer.ip}","peer_port":$peerPort}""" + "\n")
            dir.resolve("terminal.json").writeText("""{"reason":"$reason","session":"$OLD_SESSION","elapsed_ms":$terminalTime}""" + "\n")
        }
        for (name in listOf("entered", "ended", if (phoneRole) "cancel" else "surface-off")) check(dir.resolve(name).mkdir())
        return dir
    }

    private fun selected(root: File, role: VisibleControl.Role, remaining: Long = 90_000): File = with(VisibleControl) {
        root.resolve(POSTFIX_PATH).apply {
            check(mkdirs())
            resolve("fix-id").writeText("$fix\n")
            resolve("selection").writeText("$POSTFIX_SCOPE $token ${role.label} ${role.ip} ${wall + remaining} ${elapsed + remaining} $OLD_SELECTION $OLD_SESSION\n")
        }
    }

    private fun enter(root: File, role: VisibleControl.Role = phone, intent: VisibleControl.Entry = entry) =
        VisibleControl.Slot.enterPostfix(root, role, intent, { elapsed }, { wall })

    @Test fun `scope extras never fall through when incomplete mixed or wrong type`() = with(VisibleControl) {
        assertNull(entry(setOf("anything")) { null })
        assertEquals(VisibleControl.Entry(token, false), entry(setOf(EXTRA)) { token })
        assertEquals(this@VisibleControlPostfixTest.entry, entry(setOf(POSTFIX_EXTRA, FIX_EXTRA)) { if (it == FIX_EXTRA) fix else token })
        for (keys in listOf(setOf(FIX_EXTRA), setOf(POSTFIX_EXTRA), setOf(EXTRA, POSTFIX_EXTRA, FIX_EXTRA))) {
            assertEquals(VisibleControl.Entry("", true), entry(keys) { token })
        }
        assertEquals(VisibleControl.Entry("", true), entry(setOf(POSTFIX_EXTRA, FIX_EXTRA)) { null })
    }

    @Test fun `both roles use only postfix and retain old bytes and markers`() {
        for (role in listOf(phone, tv)) {
            val root = tmp.newFolder()
            val old = old(root, role)
            val before = old.listFiles()!!.associate { it.name to if (it.isFile) it.readText() else "directory" }
            val dir = selected(root, role)
            val slot = checkNotNull(enter(root, role))
            assertTrue(slot.postfix)
            assertEquals(dir, slot.directory)
            assertNull(slot.start())
            dir.resolve("approve-arm").writeText("current-tag only\n")
            assertFalse(slot.arm("wrong-tag"))
            assertTrue(slot.arm("current-tag only"))
            assertNotNull(slot.start())
            assertNull(slot.start())
            assertTrue(slot.live())
            slot.end()
            assertFalse(slot.live())
            assertNull(enter(root, role))
            assertEquals(before, old.listFiles()!!.associate { it.name to if (it.isFile) it.readText() else "directory" })
        }
    }

    @Test fun `old ended proof is required and arm media unknown or modified receipts fail`() {
        val mutations: List<(File) -> Unit> = listOf(
            { it.resolve("entered").delete() }, { it.resolve("ended").delete() }, { it.resolve("approve-arm").createNewFile() },
            { it.resolve("media-1").mkdir() }, { it.resolve("terminal.json.part").createNewFile() },
            { it.resolve("terminal.json").appendText("{}\n") }, { it.resolve("route.json").appendText(" ") },
            { it.resolve("selection").writeText(it.resolve("selection").readText().replace(VisibleControl.OLD_SELECTION, token)) },
            { it.resolve("ended/unknown").createNewFile() }
        )
        val absent = tmp.newFolder()
        selected(absent, phone)
        assertNull(enter(absent))
        for (change in mutations) {
            val root = tmp.newFolder()
            change(old(root, phone))
            val dir = selected(root, phone)
            assertNull(enter(root))
            assertFalse(dir.resolve("entered").exists())
        }
    }

    @Test fun `wrong fix wrong role legacy selector symlink and occupied slot cannot enter`() {
        val root = tmp.newFolder()
        old(root, phone)
        val dir = selected(root, phone)
        assertNull(enter(root, tv))
        assertNull(enter(root, intent = entry.copy(fix = "other")))
        assertNull(enter(root, intent = entry.copy(postfix = false)))
        assertNull(enter(root, intent = entry.copy(selection = VisibleControl.OLD_SELECTION)))
        val fixFile = dir.resolve("fix-id")
        fixFile.writeText("wrong\n")
        assertNull(enter(root))
        val link = root.resolve("other").apply { writeText(fix) }
        check(fixFile.delete())
        Files.createSymbolicLink(fixFile.toPath(), link.toPath())
        assertNull(enter(root))
        check(fixFile.delete())
        fixFile.writeText(fix)
        assertTrue(dir.resolve("cancel").mkdir())
        assertNull(enter(root))
    }

    @Test fun `wall expiry before arm elapsed rollback and new process cannot extend the slot`() {
        val root = tmp.newFolder()
        old(root, phone)
        val dir = selected(root, phone, 50_000)
        val slot = checkNotNull(enter(root))
        dir.resolve("approve-arm").writeText("current proof")
        wall += 49_999
        assertEquals(1L, slot.remainingMs())
        assertTrue(slot.arm("current proof"))
        elapsed += 50_000
        wall -= 100_000
        assertFalse(slot.live())
        assertNull(slot.start())
        assertNull(enter(root))
    }

    @Test fun `only one concurrent entry even before arm`() {
        val root = tmp.newFolder()
        old(root, phone)
        selected(root, phone)
        val pool = Executors.newFixedThreadPool(4)
        try {
            assertEquals(1, pool.invokeAll(List(10) { Callable { enter(root) } }).count { it.get() != null })
        } finally { pool.shutdownNow() }
    }
}
