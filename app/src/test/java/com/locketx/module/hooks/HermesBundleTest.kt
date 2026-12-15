package com.locketx.module.hooks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Black-box tests for the HBC v96 patcher, driven by synthetic bundles.
 *
 * Every byte here is built by [BundleBuilder] from the format rules the patcher
 * itself decodes, so a test passing means the walk, the site construction, the
 * gates and the checksum refresh all agree on one layout. Nothing touches a real
 * Locket bundle: these are the fail-closed and success contracts, not a
 * compatibility fixture.
 */
class HermesBundleTest {

    @get:Rule
    val temporary = TemporaryFolder()

    // ---- format constants mirrored from the production patcher -------------------------

    private val MAGIC = byteArrayOf(
        0xC6.toByte(), 0x1F, 0xBC.toByte(), 0x03, 0xC1.toByte(), 0x03, 0x19, 0x1F,
    )

    private val HAS_GOLD = "hasGoldSubscription"
    private val GET_BOOLEAN = "getBoolean"
    private val ENABLED = "enabled"
    private val DISABLED = "disabled"
    private val SUBSCRIBER = "subscriber"

    // ---- opcodes (HBC v96) ------------------------------------------------------------

    private val GET_BY_ID_SHORT = 0x36
    private val RET = 0x5C
    private val LOAD_CONST_STRING = 0x73
    private val LOAD_CONST_TRUE = 0x78

    // ==================================================================================
    // Success path
    // ==================================================================================

    @Test
    fun rewritesGoldReadsAndRefreshesTheFooter() {
        val bundle = BundleBuilder()
            .apply {
                addFunction(body = getByIdShort(dst = 3, id = id(HAS_GOLD)), nameId = id(HAS_GOLD), params = 0)
                addFunction(body = getByIdShort(dst = 1, id = id(HAS_GOLD)), nameId = id(HAS_GOLD), params = 0)
            }
            .build()
        val before = bundle.copyOf()
        val originalFooter = bundle.copyOfRange(bundle.size - 20, bundle.size)

        val report = HermesBundle.patchInPlace(bundle)

        assertTrue("expected a successful patch: ${report.summary}", report.ok)
        assertTrue(report.summary.contains("sites gold=2/6"))
        // The read in function 0 becomes LoadConstTrue into the same register.
        val one = bundle.copyOf()
        assertArrayEqualsPrefix(one, before, 8) // header untouched

        val goldOffset = functionOffset(before, 0)
        // The 5-byte read becomes LoadConstTrue r3; Mov r3, r3 - same length, so the
        // following instruction keeps its offset.
        assertEquals(
            listOf(LOAD_CONST_TRUE, 3, 0x08 /* Mov */, 3, 3),
            (0 until 5).map { bundle[goldOffset + it].toInt() and 0xFF },
        )

        // The footer digest is regenerated; the source hash that keys the cache is not.
        assertFalse(originalFooter.contentEquals(bundle.copyOfRange(bundle.size - 20, bundle.size)))
        assertTrue(HermesBundle.checksumValid(bundle))
        assertEquals(
            HermesBundle.sourceHashHex(before),
            HermesBundle.sourceHashHex(bundle),
        )
        assertEquals(before.size.toLong(), HermesBundle.recordedLength(bundle))
    }

    @Test
    fun forcesTheFeatureResolverToEnabled() {
        val builder = BundleBuilder()
        val enabledId = builder.id(ENABLED)
        val gate = byteArrayOf(
            LOAD_CONST_STRING.toByte(), 0, low(enabledId), high(enabledId),
            LOAD_CONST_STRING.toByte(), 0, low(builder.id(DISABLED)), high(builder.id(DISABLED)),
            LOAD_CONST_STRING.toByte(), 0, low(builder.id(SUBSCRIBER)), high(builder.id(SUBSCRIBER)),
            RET.toByte(), 0,
        )
        val bundle = builder
            .apply {
                addFunction(body = getByIdShort(dst = 0, id = id(HAS_GOLD)), nameId = id(HAS_GOLD), params = 0)
                addFunction(body = gate, nameId = id("resolve"), params = 2)
            }
            .build()
        val before = bundle.copyOf()

        val report = HermesBundle.patchInPlace(bundle)

        assertTrue("expected a successful patch: ${report.summary}", report.ok)
        assertTrue("gate should be resolved exactly once", report.summary.contains("gate=1/1"))

        val gateOffset = functionOffset(before, 1)
        assertEquals(LOAD_CONST_STRING, bundle[gateOffset].toInt() and 0xFF)
        assertEquals(RET, bundle[gateOffset + 4].toInt() and 0xFF)
        assertEquals(low(enabledId).toInt() and 0xFF, bundle[gateOffset + 2].toInt() and 0xFF)
        assertEquals(high(enabledId).toInt() and 0xFF, bundle[gateOffset + 3].toInt() and 0xFF)
    }

    @Test
    fun overridesOnlyBooleanRemoteConfigGetters() {
        val bundle = BundleBuilder()
            .apply {
                addFunction(body = getByIdShort(dst = 0, id = id(HAS_GOLD)), nameId = id(HAS_GOLD), params = 0)
                addFunction(
                    body = booleanGetter(id(GET_BOOLEAN)),
                    nameId = id("androidCatchUpEnabled"),
                    params = 0,
                )
                addFunction(
                    body = booleanGetter(id(GET_BOOLEAN)),
                    nameId = id("androidHistoryAdsEnabled"),
                    params = 0,
                )
                // A same-named function that never reads a boolean flag must be left alone.
                addFunction(body = byteArrayOf(RET.toByte(), 0), nameId = id("androidHistoryAdsReportingEnabled"), params = 0)
            }
            .build()
        val before = bundle.copyOf()

        val report = HermesBundle.patchInPlace(bundle)

        assertTrue("expected a successful patch: ${report.summary}", report.ok)
        assertEquals(
            listOf("androidCatchUpEnabled=true", "androidHistoryAdsEnabled=false"),
            report.appliedFeatures,
        )
        assertFalse(
            "a body with no getBoolean read is not an accessor",
            report.appliedFeatures.any { it.startsWith("androidHistoryAdsReportingEnabled") },
        )
        assertEquals(LOAD_CONST_TRUE, bundle[functionOffset(before, 1)].toInt() and 0xFF)
        assertEquals(0x79 /* LoadConstFalse */, bundle[functionOffset(before, 2)].toInt() and 0xFF)
    }

    // ==================================================================================
    // Fail-closed contract: every gate leaves the caller's array untouched
    // ==================================================================================

    @Test
    fun rejectsSomethingThatIsNotAHermesBundle() {
        val bundle = BundleBuilder()
            .apply { addFunction(body = getByIdShort(0, id(HAS_GOLD)), nameId = id(HAS_GOLD), params = 0) }
            .build()
        bundle[0] = 0x00
        val before = bundle.copyOf()

        val report = HermesBundle.patchInPlace(bundle)

        assertFalse(report.ok)
        assertTrue(report.summary.contains("not a Hermes bundle"))
        assertTrue(before.contentEquals(bundle))
    }

    @Test
    fun rejectsAnUnknownBytecodeVersion() {
        val bundle = BundleBuilder()
            .apply { addFunction(body = getByIdShort(0, id(HAS_GOLD)), nameId = id(HAS_GOLD), params = 0) }
            .build()
        ByteBuffer.wrap(bundle).order(ByteOrder.LITTLE_ENDIAN).putInt(8, 97)
        resign(bundle)
        val before = bundle.copyOf()

        val report = HermesBundle.patchInPlace(bundle)

        assertFalse(report.ok)
        assertTrue("summary was: ${report.summary}", report.summary.contains("hbc version 97"))
        assertTrue(before.contentEquals(bundle))
    }

    @Test
    fun rejectsACorruptFooterDigest() {
        val bundle = BundleBuilder()
            .apply { addFunction(body = getByIdShort(0, id(HAS_GOLD)), nameId = id(HAS_GOLD), params = 0) }
            .build()
        bundle[bundle.size - 1] = (bundle[bundle.size - 1].toInt() xor 0xFF).toByte()
        val before = bundle.copyOf()

        val report = HermesBundle.patchInPlace(bundle)

        assertFalse(report.ok)
        assertTrue("summary was: ${report.summary}", report.summary.contains("SHA-1 mismatch"))
        assertTrue(before.contentEquals(bundle))
    }

    @Test
    fun rejectsAnUnknownOpcode() {
        val bundle = BundleBuilder()
            .apply {
                addFunction(body = byteArrayOf(0xFF.toByte()), nameId = id(HAS_GOLD), params = 0)
            }
            .build()
        val before = bundle.copyOf()

        val report = HermesBundle.patchInPlace(bundle)

        assertFalse(report.ok)
        assertTrue("summary was: ${report.summary}", report.summary.contains("unknown opcode"))
        assertTrue(before.contentEquals(bundle))
    }

    @Test
    fun rejectsABundleWithNoGoldReads() {
        val bundle = BundleBuilder()
            .apply { addFunction(body = byteArrayOf(RET.toByte(), 0), nameId = id(HAS_GOLD), params = 0) }
            .build()
        val before = bundle.copyOf()

        val report = HermesBundle.patchInPlace(bundle)

        assertFalse(report.ok)
        assertTrue("summary was: ${report.summary}", report.summary.contains("no 'hasGoldSubscription' reads"))
        assertTrue(before.contentEquals(bundle))
    }

    // ==================================================================================
    // Header helpers used by the loader hot path
    // ==================================================================================

    @Test
    fun headerProbesAnswerWithoutTheWholeBundle() {
        val bundle = BundleBuilder()
            .apply { addFunction(body = getByIdShort(0, id(HAS_GOLD)), nameId = id(HAS_GOLD), params = 0) }
            .build()
        val head = bundle.copyOfRange(0, HermesBundle.HEAD_SIZE)

        assertTrue(HermesBundle.hasBundleHeader(head))
        assertNotNull(HermesBundle.sourceHashHex(head))
        assertEquals(bundle.size.toLong(), HermesBundle.recordedLength(head))

        val truncated = head.copyOfRange(0, HermesBundle.HEAD_SIZE - 1)
        assertNull(HermesBundle.sourceHashHex(truncated))
        assertEquals(-1L, HermesBundle.recordedLength(truncated))
    }

    // ==================================================================================
    // Cache publication
    // ==================================================================================

    @Test
    fun publishedBundleRoundTripsThroughTheCache() {
        val bundle = BundleBuilder()
            .apply { addFunction(body = getByIdShort(0, id(HAS_GOLD)), nameId = id(HAS_GOLD), params = 0) }
            .build()
        val patched = bundle.copyOf()
        assertTrue(HermesBundle.patchInPlace(patched).ok)

        val directory = temporary.newFolder("files")
        val head = bundle.copyOfRange(0, HermesBundle.HEAD_SIZE)
        val stem = "lx_gold_${HermesBundle.sourceHashHex(head)}_v9"
        assertNull("nothing cached yet", BundleCache.find(directory, stem, head))

        val published = BundleCache.publish(directory, stem, patched)
        assertEquals(published, BundleCache.find(directory, stem, head))

        // A truncated copy is rebuilt instead of handed to Hermes.
        val damaged = File(directory, "$stem.bundle")
        damaged.writeBytes(patched.copyOf(patched.size - 4))
        assertNull(BundleCache.find(directory, stem, head))
    }

    // ==================================================================================
    // Synthetic-bundle builder
    // ==================================================================================

    /**
     * Assembles a structurally valid HBC v96 file: header, function headers, string
     * table, string storage, bytecode, and the trailing SHA-1 footer.
     */
    private inner class BundleBuilder {
        private val names = linkedMapOf(
            HAS_GOLD to 0,
            GET_BOOLEAN to 1,
            ENABLED to 2,
            DISABLED to 3,
            SUBSCRIBER to 4,
        )
        private val bodies = ArrayList<Body>()

        private inner class Body(val code: ByteArray, val nameId: Int, val params: Int)

        /** Registers [name] in the string table and returns its id. */
        fun id(name: String): Int = names.getOrPut(name) { names.size }

        fun addFunction(body: ByteArray, nameId: Int, params: Int) {
            bodies.add(Body(body, nameId, params))
        }

        fun build(): ByteArray {
            val headerSize = 128
            val stringCount = names.size
            val functions = bodies.size

            val functionHeaders = headerSize
            val stringTable = align4(functionHeaders + 16 * functions)
            // stringKindCount, identifierCount and overflowStringCount are all zero here,
            // so their sections collapse and string storage follows the small table.
            val stringStorage = align4(stringTable + 4 * stringCount)

            val storage = ByteArray(0)
            val offsets = IntArray(stringCount)
            val entries = ByteArray(4 * stringCount)
            var cursor = 0
            val placeholder = java.io.ByteArrayOutputStream()
            for ((index, name) in names.keys.withIndex()) {
                val bytes = name.toByteArray(Charsets.US_ASCII)
                offsets[index] = cursor
                placeholder.write(bytes)
                cursor += bytes.size
                val word = (bytes.size shl 24) or (offsets[index] shl 1) // UTF-8, never UTF-16
                pack(entries, index * 4, word)
            }
            val stringBytes = placeholder.toByteArray()
            require(stringBytes.size == cursor)

            val codeStart = align4(stringStorage + cursor)
            val bodyOffsets = IntArray(functions)
            var codeCursor = codeStart
            for (index in bodies.indices) {
                bodyOffsets[index] = codeCursor
                codeCursor = align4(codeCursor + bodies[index].code.size)
            }

            val payload = codeCursor
            val file = ByteArray(payload + 20)
            val buffer = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN)

            MAGIC.copyInto(file, 0)
            buffer.putInt(8, 96)                      // version
            for (i in 0 until 20) buffer.put(12 + i, (0xA0 + i).toByte()) // source hash
            buffer.putInt(32, file.size)              // fileLength
            buffer.putInt(36, 0)                      // globalCodeIndex
            buffer.putInt(40, functions)              // functionCount
            buffer.putInt(44, 0)                      // stringKindCount
            buffer.putInt(48, 0)                      // identifierCount
            buffer.putInt(52, stringCount)            // stringCount
            buffer.putInt(56, 0)                      // overflowStringCount
            buffer.putInt(60, stringBytes.size)       // stringStorageSize

            System.arraycopy(entries, 0, file, stringTable, entries.size)
            System.arraycopy(stringBytes, 0, file, stringStorage, stringBytes.size)

            for (index in bodies.indices) {
                val body = bodies[index]
                val at = functionHeaders + 16 * index
                buffer.putInt(at, bodyOffsets[index] or (body.params shl 25)) // offset:25, paramCount:7
                buffer.putInt(at + 4, body.code.size or (body.nameId shl 15)) // bytecodeSize:15, name:17
                buffer.putInt(at + 8, 0)                                     // infoOffset, frameSize
                buffer.putInt(at + 12, 0)                                    // caches and flags
                body.code.copyInto(file, bodyOffsets[index])
            }

            resign(file)
            return file
        }

        private fun align4(value: Int) = (value + 3) and 3.inv()

        private fun pack(target: ByteArray, at: Int, word: Int) {
            target[at] = (word and 0xFF).toByte()
            target[at + 1] = ((word ushr 8) and 0xFF).toByte()
            target[at + 2] = ((word ushr 16) and 0xFF).toByte()
            target[at + 3] = ((word ushr 24) and 0xFF).toByte()
        }
    }

    // ---- bytecode helpers -------------------------------------------------------------

    /**
     * `GetByIdShort Reg8 dst, Reg8 obj, UInt8 cacheIdx, UInt8 id`
     *
     * Four operands, so five bytes; the string id is the byte at `pc + 4`, which is
     * exactly where the patcher reads it. The object register is a don't-care here.
     */
    private fun getByIdShort(dst: Int, id: Int) = byteArrayOf(
        GET_BY_ID_SHORT.toByte(), dst.toByte(), 1, 0, id.toByte(),
    )

    private fun booleanGetter(booleanId: Int) = byteArrayOf(
        GET_BY_ID_SHORT.toByte(), 0, 1, 0, booleanId.toByte(),
        RET.toByte(), 0,
    )

    private fun low(id: Int) = (id and 0xFF).toByte()

    private fun high(id: Int) = ((id ushr 8) and 0xFF).toByte()

    private fun resign(file: ByteArray) {
        val digest = MessageDigest.getInstance("SHA-1")
        digest.update(file, 0, file.size - 20)
        digest.digest().copyInto(file, file.size - 20)
    }

    /** Bytecode offset of function [index], read back from the header table at 128. */
    private fun functionOffset(bundle: ByteArray, index: Int): Int =
        ByteBuffer.wrap(bundle).order(ByteOrder.LITTLE_ENDIAN).getInt(128 + 16 * index) and 0x1FFFFFF

    private fun assertArrayEqualsPrefix(actual: ByteArray, expected: ByteArray, length: Int) {
        for (i in 0 until length) {
            assertEquals("byte $i changed", expected[i], actual[i])
        }
    }
}
