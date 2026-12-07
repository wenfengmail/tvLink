package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FocusScopeTest {
    @get:Rule val tmp = TemporaryFolder()
    private val phone = VisibleControl.Role.PHONE
    private val previous = "a".repeat(32)
    private val token = "b".repeat(32)
    private val pin = "c".repeat(64)
    private val scope = PublicClock.FOCUS_SCOPE
    private val entry = VisibleControl.Entry(token, false, qualified = true, qualifiedScope = scope)

    private fun row(scope: String, selection: String) = "$scope $selection phone 192.0.2.11 192.0.2.12 5000 4000 $pin\n"

    @Test fun `intent scope and slot row must select the same allowlisted version BitsUT`() {
        assertEquals(entry, VisibleControl.entry(setOf(PublicClock.FOCUS_EXTRA, PublicClock.PEER_HINT_EXTRA)) { token })
        assertFalse(VisibleControl.entry(setOf(PublicClock.EXTRA, PublicClock.FOCUS_EXTRA)) { token }!!.qualified)
        assertNull(PublicClock.parse(row(scope, token).trimEnd(), token, phone))
        assertNull(PublicClock.parse(row(PublicClock.SCOPE, token).trimEnd(), token, phone, scope))
        assertNull(PublicClock.path("../qualified-live-1"))
        assertEquals(scope, PublicClock.parse(row(scope, token).trimEnd(), token, phone, scope)?.scope)
    }

    @Test fun `R1 requires the terminal no media predecessor and claims only its new slot BitsUT`() {
        val root = tmp.newFolder()
        val old = root.resolve(PublicClock.PATH).apply { check(mkdirs()) }
        old.resolve("selection").writeText(row(PublicClock.SCOPE, previous))
        for (name in listOf("entered", "claimed", "armed", "cancel")) check(old.resolve(name).mkdir())
        for (name in listOf("approve-arm", "route.json", "terminal.json")) old.resolve(name).writeText("fixture\n")
        val fresh = root.resolve(PublicClock.path(scope)!!).apply { check(mkdir()) }
        fresh.resolve("selection").writeText(row(scope, token))
        fun enter(value: VisibleControl.Entry = entry) =
            VisibleControl.Slot.enterQualified(root, phone, value, { 1000 }, { 2000 }, "192.0.2.12")
        assertNull(enter())
        check(old.resolve("ended").mkdir())
        check(old.resolve("media-1").mkdir())
        assertNull(enter())
        check(old.resolve("media-1").delete())
        assertNull(enter(entry.copy(selection = previous)))
        val before = old.list()!!.toSet()
        val slot = checkNotNull(enter())
        assertEquals(fresh, slot.directory)
        assertEquals(before, old.list()!!.toSet())
        assertNull(enter())
    }
}
