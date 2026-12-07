package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class VisibleControlTest {
    @get:Rule val tmp = TemporaryFolder()
    private val token = "a".repeat(32)
    private val tag = "AB123456789012CD"
    private val phone = VisibleControl.Role.PHONE
    private val tv = VisibleControl.Role.TV
    private val tuple = WiredSocketRoute.Endpoints(phone.ip, 42600, tv.ip, SecureLink.PORT)
    private val wifi = VisibleControl.Network("wlan0", true, false, false)
    private val ethernet = VisibleControl.Network("eth0", false, true, false)
    private var elapsed = 100L
    private var wall = 1_000_000L

    private fun select(root: File, role: VisibleControl.Role = phone, span: Long = 90_000): File {
        val dir = root.resolve(VisibleControl.PATH)
        assertTrue(dir.mkdirs())
        dir.resolve("selection").writeText("${VisibleControl.SCOPE} $token ${role.label} ${role.ip} ${wall + span} ${elapsed + span}\n")
        return dir
    }

    private fun enter(root: File, role: VisibleControl.Role = phone, selection: String = token) =
        VisibleControl.Slot.enter(root, role, selection, { elapsed }, { wall })

    @Test fun `exact identities and roles are required`() {
        assertTrue(phone.identity("23127PN0CC", "houji", "Xiaomi", 36))
        assertTrue(tv.identity("S905L3AB", "S905L3AB", "Amlogic", 28))
        assertFalse(phone.identity("S905L3AB", "S905L3AB", "Amlogic", 28))
        assertFalse(tv.identity("S905L3AB", "unknown", "Amlogic", 28))
        assertFalse(phone.identity("23127PN0CC", "houji", "Xiaomi", 35))
    }

    @Test fun `phone and tv prove their own inverse route only`() {
        assertEquals(tuple, VisibleControl.prove(phone, tuple, listOf(wifi), tag, 10456)?.endpoints)
        val reverse = WiredSocketRoute.Endpoints(tv.ip, SecureLink.PORT, phone.ip, 42600)
        assertEquals(reverse, VisibleControl.prove(tv, reverse, listOf(ethernet), tag, 10035)?.endpoints)
        assertNull(VisibleControl.prove(tv, tuple, listOf(wifi), tag, 10035))
        assertNull(VisibleControl.prove(phone, tuple.copy(localIp = "192.168.31.80"), listOf(ethernet), tag, 10456))
        assertNull(VisibleControl.prove(phone, tuple.copy(peerPort = 5555), listOf(wifi), tag, 10456))
        assertNull(VisibleControl.prove(phone, tuple, listOf(wifi), tag, 2000))
        assertNull(VisibleControl.prove(phone, tuple, listOf(wifi), "unpaired", 10456))
    }

    @Test fun `ambiguous unavailable vpn and wrong interface do not prove route`() {
        for (networks in listOf(null, emptyList(), listOf(wifi, wifi), listOf(ethernet), listOf(wifi.copy(vpn = true)),
            listOf(wifi.copy(iface = null)), listOf(wifi.copy(iface = "eth0")), listOf(wifi.copy(ethernet = true)))) {
            assertNull(VisibleControl.prove(phone, tuple, networks, tag, 10456))
        }
        assertNull(VisibleControl.prove(phone, null, listOf(wifi), tag, 10456))
    }

    @Test fun `explicit visible slot coexists with spent historical quotas`() {
        val root = tmp.newFolder()
        val old = root.resolve("probe013/phone-wired-1/media-1")
        assertTrue(old.mkdirs())
        val dir = select(root)
        val slot = checkNotNull(enter(root))
        val auth = checkNotNull(VisibleControl.prove(phone, tuple, listOf(wifi), tag, 10456)).armToken(token)
        assertNull(slot.start())
        assertFalse(slot.arm(auth))
        dir.resolve("approve-arm").writeText(auth.replace(tag, "FF".repeat(8)))
        assertFalse(slot.arm(auth))
        assertFalse(dir.resolve("claimed").exists())
        dir.resolve("approve-arm").writeText(auth + "\n")
        assertTrue(slot.arm(auth))
        assertTrue(dir.resolve("claimed").isDirectory)
        assertTrue(dir.resolve("armed").isDirectory)
        assertEquals(dir.resolve("media-1"), slot.start())
        assertNull(slot.start())
        assertTrue(slot.live()) // Returning to the wall can keep this socket alive.
        slot.end()
        assertTrue(old.isDirectory)
        assertTrue(dir.resolve("ended").isDirectory)
        assertFalse(slot.live())
        assertNull(enter(root))
    }

    @Test fun `unknown old and changed selections fail closed`() {
        assertNull(enter(tmp.newFolder()))
        val root = tmp.newFolder()
        val dir = select(root)
        assertNull(enter(root, tv))
        assertNull(enter(root, selection = "b".repeat(32)))
        assertTrue(dir.resolve("route.json.part").createNewFile())
        assertNull(enter(root))
    }

    @Test fun `only one process can enter a selected slot`() {
        val root = tmp.newFolder()
        select(root)
        val pool = Executors.newFixedThreadPool(4)
        try {
            assertEquals(1, pool.invokeAll(List(12) { Callable { enter(root) } }).mapNotNull { it.get() }.size)
        } finally { pool.shutdownNow() }
        assertNull(enter(root))
    }

    @Test fun `expiry counts wall waiting and a rollback cannot extend it`() {
        val root = tmp.newFolder()
        val dir = select(root)
        val slot = checkNotNull(enter(root))
        dir.resolve("approve-arm").writeText("matching authorized receipt")
        elapsed += 89_999
        assertEquals(1L, slot.remainingMs())
        assertTrue(slot.arm("matching authorized receipt"))
        elapsed++
        wall -= 5_000
        assertFalse(slot.live())
        assertNull(slot.start())
        assertNull(enter(root))
    }

    @Test fun `cancel before launch does not allow restart`() {
        val root = tmp.newFolder()
        val dir = select(root)
        val slot = checkNotNull(enter(root))
        assertTrue(dir.resolve("cancel").mkdir())
        assertFalse(slot.live())
        assertFalse(slot.arm("matching authorized receipt"))
        assertNull(slot.start())
        assertNull(enter(root))
    }

    @Test fun `invalid or already elapsed windows cannot enter`() {
        for (span in listOf(-1L, 0L, 90_001L)) {
            val root = tmp.newFolder()
            select(root, span = span)
            assertNull(enter(root))
        }
    }
}
