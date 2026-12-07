package dev.tvlink.testsource

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SourceRunStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `every attempt gets a new directory and preserves partial and legacy data BitsUT`() {
        val root = temporary.root
        val legacy = File(root, "source008/run-1/source.v1.bin")
        checkNotNull(legacy.parentFile).mkdirs(); legacy.writeText("legacy")
        val first = SourceRunStore.create(root)
        File(first.directory, "source.v1.bin").writeText("partial")
        val second = SourceRunStore.create(root)
        assertNotEquals(first.directory, second.directory)
        assertEquals("partial", File(first.directory, "source.v1.bin").readText())
        assertEquals("legacy", legacy.readText())
        assertTrue(second.directory.isDirectory)
    }

    @Test fun `colliding identity fails without overwriting its original journal BitsUT`() {
        val identity = "12345678-1234-1234-1234-123456789abc"
        val first = SourceRunStore.create(temporary.root) { identity }
        val evidence = File(first.directory, "source.v1.bin").apply { writeText("original") }
        assertThrows(IllegalStateException::class.java) { SourceRunStore.create(temporary.root) { identity } }
        assertEquals("original", evidence.readText())
    }

    @Test fun `untrusted path cannot escape private root BitsUT`() {
        assertThrows(IllegalArgumentException::class.java) { SourceRunStore.create(temporary.root) { "../../other" } }
        assertEquals(0, File(temporary.root, "source-link001").listFiles()!!.size)
    }

    @Test fun `only unique native hardware successful posts count BitsUT`() {
        val posts = SourcePosts()
        assertFalse(posts.accept(0, false, 1920, 1080, true))
        assertFalse(posts.accept(0, true, 1280, 720, true))
        assertFalse(posts.accept(0, true, 1920, 1080, false))
        assertEquals(0L, posts.valid)
        assertTrue(posts.accept(0, true, 1920, 1080, true))
        assertFalse(posts.accept(0, true, 1920, 1080, true))
        assertTrue(posts.accept(4, true, 1920, 1080, true))
        assertFalse(posts.accept(1, true, 1920, 1080, true))
        assertFalse(posts.accept(108_000, true, 1920, 1080, true))
        assertEquals(2L, posts.valid)
    }

    @Test fun `full run retains 108000 slots and thirty minute endpoint BitsUT`() {
        val cadence = SourceCadence(1_000)
        val posts = SourcePosts()
        repeat(108_000) { i ->
            val slot = cadence.next(1_000 + i * SourceCadence.SECOND_NS / 60)
            assertTrue(posts.accept(slot, true, 1920, 1080, true))
        }
        assertEquals(108_000L, posts.valid)
        assertEquals(1_800_000_001_000L, cadence.endNs)
    }
}
