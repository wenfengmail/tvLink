package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class FunctionalScopeTest {
    @get:Rule val tmp = TemporaryFolder()
    // Public synthetic receipts; expectations use the real platform SHA-256 implementation.
    private fun receipt(role: VisibleControl.Role, name: String) = "{\"fixture\":\"${role.label}-$name\"}\n"
    private fun digest(value: String) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    private val hashes = VisibleControl.ExpectedHashes(
        digest(receipt(VisibleControl.Role.PHONE, "route.json")),
        digest(receipt(VisibleControl.Role.TV, "route.json")),
        digest(receipt(VisibleControl.Role.PHONE, "terminal.json")),
        digest(receipt(VisibleControl.Role.TV, "terminal.json")))
    private val scope = PublicClock.FUNCTIONAL_SCOPE
    private val old = "a".repeat(32)
    private val token = "b".repeat(32)
    private val pin = "c".repeat(64)
    private val entry = VisibleControl.Entry(token, false, qualified = true, qualifiedScope = scope)

    @Test fun `functional entry is explicit and shares the existing wall focus policy BitsUT`() {
        assertEquals(entry, VisibleControl.entry(setOf(PublicClock.FUNCTIONAL_EXTRA, PublicClock.PEER_HINT_EXTRA)) { token })
        for (other in listOf(PublicClock.FOCUS_EXTRA, PublicClock.EXTRA, VisibleControl.EXTRA, VisibleControl.FIX_EXTRA)) {
            val ambiguous = checkNotNull(VisibleControl.entry(setOf(PublicClock.FUNCTIONAL_EXTRA, other)) { token })
            assertFalse(ambiguous.qualified)
            assertEquals("", ambiguous.selection)
        }
        assertTrue(PublicClock.hasWallFocus(scope))
        assertTrue(PublicClock.hasWallFocus(PublicClock.FOCUS_SCOPE))
        assertFalse(PublicClock.hasWallFocus(PublicClock.SCOPE))
        val r3 = PublicClock.FUNCTIONAL_R3_SCOPE
        assertEquals("probe016/$r3", PublicClock.path(r3))
        assertTrue(PublicClock.hasWallFocus(r3))
        assertEquals(entry.copy(qualifiedScope = r3), VisibleControl.entry(setOf(PublicClock.FUNCTIONAL_R3_EXTRA)) { token })
        assertFalse(checkNotNull(VisibleControl.entry(setOf(PublicClock.FUNCTIONAL_EXTRA, PublicClock.FUNCTIONAL_R3_EXTRA)) {
            token
        }).qualified)
        val r4 = PublicClock.FUNCTIONAL_R4_SCOPE
        assertEquals("probe016/$r4", PublicClock.path(r4))
        assertTrue(PublicClock.hasWallFocus(r4))
        assertEquals(entry.copy(qualifiedScope = r4), VisibleControl.entry(setOf(PublicClock.FUNCTIONAL_R4_EXTRA)) { token })
        assertFalse(checkNotNull(VisibleControl.entry(setOf(PublicClock.FUNCTIONAL_R3_EXTRA, PublicClock.FUNCTIONAL_R4_EXTRA)) {
            token
        }).qualified)
        assertNull(PublicClock.path("functional-live-r5"))
    }

    @Test fun `final slot requires ended unarmed R1 and permits exactly one launch without touching R1 BitsUT`() {
        for (role in VisibleControl.Role.entries) {
            val root = tmp.newFolder()
            val local = if (role == VisibleControl.Role.PHONE) "192.0.2.11" else "192.0.2.12"
            val peer = if (role == VisibleControl.Role.PHONE) "192.0.2.12" else "192.0.2.11"
            fun row(scope: String, nonce: String) = "$scope $nonce ${role.label} $local $peer 5000 4000 $pin\n"
            val prior = root.resolve(PublicClock.path(PublicClock.FOCUS_SCOPE)!!).apply { check(mkdirs()) }
            prior.resolve("selection").writeText(row(PublicClock.FOCUS_SCOPE, old))
            check(prior.resolve("entered").mkdir())
            check(prior.resolve(if (role == VisibleControl.Role.TV) "surface-off" else "cancel").mkdir())
            prior.resolve("route.json").writeText("route\n")
            prior.resolve("terminal.json").writeText("terminal\n")
            val final = root.resolve(PublicClock.path(scope)!!).apply { check(mkdir()) }
            val selection = final.resolve("selection").apply { writeText(row(scope, token)) }
            fun enter(selected: VisibleControl.Entry = entry, elapsed: Long = 1000) =
                VisibleControl.Slot.enterQualified(root, role, selected, { elapsed }, { 2000 }, peer)

            assertNull(enter())
            check(prior.resolve("ended").mkdir())
            check(prior.resolve("armed").mkdir())
            assertNull(enter())
            check(prior.resolve("armed").delete())
            selection.writeText(row(scope, old))
            assertNull(enter(entry.copy(selection = old)))
            selection.writeText(row(PublicClock.FOCUS_SCOPE, token))
            assertNull(enter())
            selection.writeText(row(scope, token))
            assertNull(enter(elapsed = 4000))
            val before = prior.list()!!.toSet()
            val slot = checkNotNull(enter())
            assertEquals(final, slot.directory)
            assertNull(enter())
            assertNull(slot.start())
            final.resolve("approve-arm").writeText("current socket\n")
            assertFalse(slot.arm("different socket"))
            assertTrue(slot.arm("current socket"))
            assertNotNull(slot.start())
            assertNull(slot.start())
            slot.end()
            assertFalse(slot.live())
            assertEquals(before, prior.list()!!.toSet())
            assertEquals("route\n", prior.resolve("route.json").readText())
            assertEquals("terminal\n", prior.resolve("terminal.json").readText())
        }
    }

    @Test fun `R3 requires ended armed R2 without media or symlinks BitsUT`() =
        verifyArmedPredecessor(scope, PublicClock.FUNCTIONAL_R3_SCOPE)

    @Test fun `stallfix entry requires the exact build fix and preserves reviewed R4 crash files`() {
        val r4 = PublicClock.FUNCTIONAL_R4_SCOPE
        val fix = PublicClock.STALLFIX_SCOPE
        val oldToken = "d8e8ca73c230b0a34c0bec7919a3869b"
        val extras = setOf(PublicClock.STALLFIX_EXTRA, PublicClock.STALLFIX_FIX_EXTRA)
        val selected = checkNotNull(VisibleControl.entry(extras) {
            if (it == PublicClock.STALLFIX_FIX_EXTRA) PublicClock.STALLFIX_FIX_ID else token
        })
        assertEquals(fix, selected.qualifiedScope)
        assertTrue(PublicClock.hasWallFocus(fix))
        assertFalse(checkNotNull(VisibleControl.entry(setOf(PublicClock.STALLFIX_EXTRA)) { token }).qualified)
        assertFalse(checkNotNull(VisibleControl.entry(extras + PublicClock.FUNCTIONAL_R4_EXTRA) { token }).qualified)
        for (role in VisibleControl.Role.entries) {
            val root = tmp.newFolder()
            val phone = role == VisibleControl.Role.PHONE
            val peer = VisibleControl.Role.entries.single { it != role }.ip
            fun row(scope: String, id: String) = "$scope $id ${role.label} ${role.ip} $peer 121000 121000 $pin\n"
            val prior = root.resolve("probe016/$r4").apply { check(mkdirs()) }
            val fresh = root.resolve("probe016/$fix").apply { check(mkdir()) }
            fresh.resolve("selection").writeText(row(fix, token))
            fun enter(candidate: VisibleControl.Entry = selected, expectedPeer: String = peer) =
                VisibleControl.Slot.enterQualified(root, role, candidate, { 1000 }, { 1000 }, expectedPeer, hashes, hashes)

            prior.resolve("selection").writeText(row(r4, oldToken))
            assertNull(enter())
            assertNull(enter(selected.copy(selection = oldToken, qualifiedScope = r4))) // R4 is frozen on the fixed APK.
            for (n in listOf("entered", "claimed", "armed") + if (phone) listOf("ended") else listOf("cancel", "media-1")) {
                check(prior.resolve(n).mkdir())
            }
            prior.resolve("approve-arm").writeText("bound socket\n")
            prior.resolve("route.json").writeText(receipt(role, "route.json"))
            if (phone) prior.resolve("terminal.json").writeText(receipt(role, "terminal.json"))
            else for (n in listOf("wall.json", "clock.status")) prior.resolve(n).writeText("bounded receipt\n")
            assertNull(enter(selected.copy(fix = "wrong-build")))
            if (phone) assertNull(enter(expectedPeer = "192.0.2.99"))
            val forbidden = prior.resolve(if (phone) "media-1" else "terminal.json")
            forbidden.writeText("unsupported receipt")
            assertNull(enter())
            check(forbidden.delete())
            if (!phone) {
                val marker = prior.resolve("cancel")
                check(marker.delete())
                assertNull(enter())
                check(marker.mkdir())
                val residue = prior.resolve("media-1/counts.json")
                residue.writeText("nonempty media")
                assertNull(enter())
                check(residue.delete())
                val dir = prior.resolve("media-1")
                check(dir.delete())
                Files.createSymbolicLink(dir.toPath(), marker.toPath())
                assertNull(enter())
                check(dir.delete() && dir.mkdir())
            }
            val route = prior.resolve("route.json")
            route.appendText("changed")
            assertNull(enter())
            route.writeText(receipt(role, "route.json"))
            assertNull(VisibleControl.Slot.enterQualified(root, role, selected, { 1000 }, { 1000 }, peer))
            if (phone) {
                val terminal = prior.resolve("terminal.json")
                terminal.appendText("changed")
                assertNull(enter())
                terminal.writeText(receipt(role, "terminal.json"))
            }
            val before = prior.listFiles()!!.associate { it.name to if (it.isFile) it.readText() else null }
            val slot = checkNotNull(enter())
            assertEquals(PublicClock.BUDGET_MS, slot.remainingMs())
            assertNull(enter())
            assertNull(slot.start())
            fresh.resolve("approve-arm").writeText("new socket\n")
            assertTrue(slot.arm("new socket"))
            assertNotNull(slot.start())
            assertNull(slot.start())
            check(fresh.resolve("cancel").mkdir())
            assertFalse(slot.live())
            assertEquals(before, prior.listFiles()!!.associate { it.name to if (it.isFile) it.readText() else null })
        }
    }

    private fun verifyArmedPredecessor(previousScope: String, nextScope: String) {
        for (role in VisibleControl.Role.entries) {
            val root = tmp.newFolder()
            val local = role.ip
            val peer = VisibleControl.Role.entries.single { it != role }.ip
            fun row(scope: String, nonce: String) = "$scope $nonce ${role.label} $local $peer 5000 4000 $pin\n"
            fun priorSlot(scope: String, nonce: String) = root.resolve(PublicClock.path(scope)!!).apply {
                check(mkdirs())
                resolve("selection").writeText(row(scope, nonce))
                for (name in listOf("entered", "claimed", "armed")) check(resolve(name).mkdir())
                for (name in listOf("approve-arm", "route.json", "terminal.json")) resolve(name).writeText("receipt\n")
                if (role == VisibleControl.Role.TV) resolve("wall.json").writeText("wall\n")
            }
            if (previousScope != scope) check(priorSlot(scope, "d".repeat(32)).resolve("ended").mkdir())
            val prior = priorSlot(previousScope, old)
            val current = root.resolve(PublicClock.path(nextScope)!!).apply { check(mkdir()) }
            val newEntry = entry.copy(qualifiedScope = nextScope)
            val selection = current.resolve("selection").apply { writeText(row(nextScope, token)) }
            fun enter(selected: VisibleControl.Entry = newEntry, expected: String? = peer) =
                VisibleControl.Slot.enterQualified(root, role, selected, { 1000 }, { 2000 }, expected)

            assertNull(enter())
            check(prior.resolve("ended").mkdir())
            for (name in listOf("media-1", "clock.query.part", "foreign")) {
                val unexpected = prior.resolve(name).apply { check(mkdir()) }
                assertNull(enter())
                check(unexpected.delete())
            }
            val status = prior.resolve("clock.status")
            java.nio.file.Files.createSymbolicLink(status.toPath(), prior.resolve("route.json").toPath())
            assertNull(enter())
            check(status.delete())
            status.writeText("0".repeat(1025))
            assertNull(enter())
            status.writeText("clock\n")
            selection.writeText(row(nextScope, old))
            assertNull(enter(newEntry.copy(selection = old)))
            selection.writeText(row(nextScope, token))
            if (role == VisibleControl.Role.PHONE) assertNull(enter(expected = "192.0.2.12"))
            val before = prior.listFiles()!!.associate { it.name to if (it.isFile) it.readText() else null }
            assertEquals(current, checkNotNull(enter()).directory)
            assertNull(enter())
            assertNull(enter(entry.copy(selection = old, qualifiedScope = previousScope)))
            assertEquals(before, prior.listFiles()!!.associate { it.name to if (it.isFile) it.readText() else null })
        }
    }
}
