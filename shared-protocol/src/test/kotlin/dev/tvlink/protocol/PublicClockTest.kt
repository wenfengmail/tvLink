package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PublicClockTest {
    @get:Rule val tmp = TemporaryFolder()
    private val phone = VisibleControl.Role.PHONE
    private val tv = VisibleControl.Role.TV
    private val token = "a".repeat(32)
    private val pin = "b".repeat(64)
    private val elapsed = 100_000_000L
    private val wall = 1_796_500_000_000L
    private val intent = VisibleControl.Entry(token, false, qualified = true)
    // Public synthetic receipts; expectations use the real platform SHA-256 implementation.
    private fun receipt(role: VisibleControl.Role, name: String) = "{\"fixture\":\"${role.label}-$name\"}\n"
    private fun digest(value: String) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    private val hashes = VisibleControl.ExpectedHashes(
        digest(receipt(VisibleControl.Role.PHONE, "route.json")),
        digest(receipt(VisibleControl.Role.TV, "route.json")),
        digest(receipt(VisibleControl.Role.PHONE, "terminal.json")),
        digest(receipt(VisibleControl.Role.TV, "terminal.json")))

    private fun row(role: VisibleControl.Role = phone, budget: Long = PublicClock.BUDGET_MS): String {
        val (local, peer) = if (role == phone) "192.0.2.12" to "192.0.2.13" else "192.0.2.13" to "192.0.2.12"
        return "${PublicClock.SCOPE} $token ${role.label} $local $peer ${wall + budget} ${elapsed + budget} $pin"
    }

    private fun prepare(root: File, role: VisibleControl.Role): Pair<File, File> {
        val old = root.resolve(VisibleControl.POSTFIX_PATH).apply { check(mkdirs()) }
        with(VisibleControl) {
            val expiry = if (role == phone) "1796330876865 796733955" else "1796330877740 24331050"
            old.resolve("selection").writeText("$POSTFIX_SCOPE ${PublicClock.OLD_SELECTION} ${role.label} ${role.ip} $expiry $OLD_SELECTION $OLD_SESSION\n")
            old.resolve("fix-id").writeText("$FIX_ID\n")
        }
        for (name in listOf("route.json", "terminal.json")) {
            old.resolve(name).writeText(receipt(role, name))
        }
        for (name in listOf("entered", "ended", "cancel")) check(old.resolve(name).mkdir())
        val fresh = root.resolve(PublicClock.PATH).apply { check(mkdir()) }
        fresh.resolve("selection").writeText(row(role) + "\n")
        return old to fresh
    }

    @Test fun `only the new distinct debug extra selects qualified entry`() {
        assertEquals(intent, VisibleControl.entry(setOf(PublicClock.EXTRA)) { token })
        assertFalse(VisibleControl.entry(setOf(PublicClock.EXTRA, VisibleControl.POSTFIX_EXTRA)) { token }!!.qualified)
        assertFalse(VisibleControl.entry(setOf(PublicClock.PEER_HINT_EXTRA)) { token }!!.qualified)
        assertEquals("", VisibleControl.entry(setOf(PublicClock.EXTRA)) { null }!!.selection)
        assertNull(PublicClock.parse(row().replace(token, PublicClock.OLD_SELECTION), PublicClock.OLD_SELECTION, phone))
    }

    @Test fun `both monotonic and wall expiry are bounded independently`() {
        val bind = checkNotNull(PublicClock.parse(row(), token, phone))
        assertEquals(120_000L, bind.remaining(elapsed, wall))
        assertEquals(0L, bind.remaining(elapsed - 1, wall))
        assertEquals(0L, bind.remaining(elapsed, wall - 1))
        assertEquals(1L, bind.remaining(elapsed + 119_999, wall + 119_999))
        assertEquals(0L, bind.remaining(elapsed + 120_000, wall))
        assertEquals(0L, bind.remaining(elapsed, wall + 120_000))
        assertEquals(0L, bind.remaining(0, wall))
        assertNull(PublicClock.parse(row(), token, tv))
        assertNull(PublicClock.parse(row().replace("192.0.2.12", "127.0.0.1"), token, phone))
    }

    @Test fun `challenge limits writes and rejects delayed duplicate callbacks`() {
        val clock = PublicClock.Challenge()
        assertFalse(clock.begin(token, 0))
        assertTrue(clock.begin(token, elapsed))
        assertFalse(clock.fresh(elapsed))
        clock.published(elapsed)
        assertTrue(clock.fresh(elapsed + PublicClock.ARM_FRESH_MS))
        assertFalse(clock.fresh(elapsed + PublicClock.ARM_FRESH_MS + 1))
        val next = "c".repeat(32)
        assertFalse(clock.begin(next, elapsed + 499))
        assertTrue(clock.begin(next, elapsed + 500))
        assertFalse(clock.fresh(elapsed + 500))
        assertFalse(clock.begin(token, elapsed + 1000))
        clock.end()
        clock.published(elapsed + 500)
        assertFalse(clock.fresh(elapsed + 500))
        assertFalse(clock.begin("d".repeat(32), elapsed + 1000))
    }

    @Test fun `both roles require spent old pair without arm or media and current selection`() {
        for (role in listOf(phone, tv)) {
            val root = tmp.newFolder()
            val (old, fresh) = prepare(root, role)
            val target = if (role == phone) "192.0.2.13" else null
            fun enter(peer: String? = target) = VisibleControl.Slot.enterQualified(root, role, intent, { elapsed }, { wall }, peer, hashes, hashes)
            val media = old.resolve("media-1").apply { check(mkdir()) }
            assertNull(enter())
            assertTrue(media.delete())
            if (role == phone) assertNull(enter("192.0.2.40"))
            val slot = checkNotNull(enter())
            assertNull(enter())
            assertTrue(slot.state(elapsed, wall, 0, false).live)
            fresh.resolve("selection").writeText(row(role).replace(pin, "9".repeat(64)) + "\n")
            assertFalse(slot.state(elapsed, wall, 0, false).live)
            fresh.resolve("approve-arm").writeText("bound route\n")
            assertFalse(slot.arm("bound route"))
            assertNull(slot.start())
            slot.end()
            assertTrue(slot.state(elapsed, wall, 0, false).ended)
            assertNull(enter())
        }
    }

    @Test fun `modified old raw or expired new slot cannot be entered`() {
        val root = tmp.newFolder()
        val (old, fresh) = prepare(root, phone)
        val terminal = old.resolve("terminal.json")
        val exact = terminal.readBytes()
        terminal.appendText("\n")
        fun enter() = VisibleControl.Slot.enterQualified(root, phone, intent, { elapsed }, { wall }, "192.0.2.13", hashes, hashes)
        assertNull(enter())
        terminal.writeBytes(exact)
        fresh.resolve("selection").writeText(row(budget = 0) + "\n")
        assertNull(enter())
        fresh.resolve("selection").writeText(row(budget = PublicClock.BUDGET_MS + 1) + "\n")
        assertNull(enter())
    }
    @Test fun `public default rejects synthetic receipts for both roles`() {
        for (role in VisibleControl.Role.entries) {
            val root = tmp.newFolder()
            prepare(root, role)
            assertNull(VisibleControl.Slot.enterQualified(root, role, intent, { elapsed }, { wall }, "192.0.2.13"))
            assertNotNull(VisibleControl.Slot.enterQualified(root, role, intent, { elapsed }, { wall },
                if (role == phone) "192.0.2.13" else null, hashes, hashes))
        }
    }

}
