package com.locketx.module.hooks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AutoPatchStateTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun sourceAndSchemaChangesInvalidateOnlyOwnedCaches() {
        val directory = temporary.newFolder("cache")
        val first = head(1)
        val initialized = AutoPatchState.observe(directory, "lx_gold_", "v9", first)
        assertTrue(initialized.initialized)
        assertFalse(initialized.changed)
        assertNull(initialized.previousHash)

        val same = AutoPatchState.observe(directory, "lx_gold_", "v9", first)
        assertFalse(same.initialized)
        assertFalse(same.changed)
        assertEquals(0, same.removedFiles)

        File(directory, "lx_gold_old.bundle").writeText("old")
        File(directory, "lx_gold_write.tmp").writeText("temp")
        val unrelated = File(directory, "account.db").apply { writeText("keep") }
        val second = AutoPatchState.observe(directory, "lx_gold_", "v9", head(2))
        assertTrue(second.changed)
        assertEquals(2, second.removedFiles)
        assertTrue(unrelated.isFile)

        File(directory, "lx_gold_schema.bundle").writeText("old-schema")
        val schema = AutoPatchState.observe(directory, "lx_gold_", "v10", head(2))
        assertTrue(schema.changed)
        assertEquals(1, schema.removedFiles)
    }

    /**
     * The regression this state exists for: two bundles loaded by one app must not delete
     * each other's cache. Under the old single-hash state the second load pruned the
     * first one's ~10 MB copy, so every launch re-read and re-patched both.
     */
    @Test
    fun twoBundlesKeepBothCaches() {
        val directory = temporary.newFolder("cache")
        val a = head(1)
        val b = head(2)
        val cacheA = cacheFile(directory, a)
        val cacheB = cacheFile(directory, b)

        AutoPatchState.observe(directory, "lx_gold_", "v9", a)
        cacheA.writeText("A")
        val firstB = AutoPatchState.observe(directory, "lx_gold_", "v9", b)
        assertEquals("bundle A's cache is not stale", 0, firstB.removedFiles)
        assertTrue(cacheA.isFile)
        cacheB.writeText("B")

        // Back to A on the next load: neither cache may be taken away.
        val againA = AutoPatchState.observe(directory, "lx_gold_", "v9", a)
        assertEquals(0, againA.removedFiles)
        assertFalse("A was already remembered", againA.changed)
        assertTrue(cacheA.isFile)
        assertTrue(cacheB.isFile)

        val againB = AutoPatchState.observe(directory, "lx_gold_", "v9", b)
        assertEquals(0, againB.removedFiles)
        assertTrue(cacheA.isFile)
        assertTrue(cacheB.isFile)
    }

    /** The state file is bounded: old sources are evicted, and their caches with them. */
    @Test
    fun remembersOnlyTheMostRecentSources() {
        val directory = temporary.newFolder("cache")
        val caches = (1..5).map { seed ->
            val file = cacheFile(directory, head(seed))
            AutoPatchState.observe(directory, "lx_gold_", "v9", head(seed))
            file.writeText("bundle $seed")
            file
        }

        assertFalse("seed 1 fell out of the window", caches[0].isFile)
        assertTrue(caches[1].isFile)
        assertTrue(caches[2].isFile)
        assertTrue(caches[3].isFile)
        assertTrue(caches[4].isFile)
    }

    /** An unreadable or pre-multi-bundle state file is rebuilt, not trusted partially. */
    @Test
    fun legacyStateFileIsRebuilt() {
        val directory = temporary.newFolder("cache")
        File(directory, ".lx_gold_auto_patch").writeText("v9\n${hash(head(1))}\n")
        val stale = cacheFile(directory, head(1)).apply { writeText("stale") }

        val observation = AutoPatchState.observe(directory, "lx_gold_", "v9", head(2))

        assertTrue("a legacy file carries no remembered source", observation.initialized)
        assertEquals(1, observation.removedFiles)
        assertFalse(stale.isFile)
    }

    private fun cacheFile(directory: File, head: ByteArray) =
        File(directory, "lx_gold_${hash(head)}_v9.bundle")

    private fun hash(head: ByteArray) = requireNotNull(HermesBundle.sourceHashHex(head))

    private fun head(seed: Int): ByteArray {
        val value = ByteArray(HermesBundle.HEAD_SIZE)
        byteArrayOf(0xC6.toByte(), 0x1F, 0xBC.toByte(), 0x03, 0xC1.toByte(), 0x03, 0x19, 0x1F)
            .copyInto(value)
        ByteBuffer.wrap(value).order(ByteOrder.LITTLE_ENDIAN).putInt(8, 96).putInt(32, 4096)
        for (index in 12 until 32) value[index] = (seed + index).toByte()
        return value
    }
}
