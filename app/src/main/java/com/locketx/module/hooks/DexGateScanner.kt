package com.locketx.module.hooks

import java.io.File
import java.util.zip.ZipFile

/**
 * Finds Locket's feature-configuration snapshot class without knowing its name.
 *
 * ## Why a dex scan
 *
 * Locket 2.4.1 is a Compose/RevenueCat app, not React Native: there is no Hermes bundle
 * to patch, so the native path is to hook the class that decides "is this feature on".
 * That class is R8-renamed on every release (`q85` in 2.4.1, something else in 2.4.2),
 * which is exactly the situation [HermesBundle] solves for JS by resolving *names inside
 * a known format*. Here the format is the dex, and the stable thing is the class's shape:
 *
 *  - it is constructed as `(long, Map)` - an immutable snapshot of fetched values,
 *  - it holds that map in an instance field of type `java.util.Map`,
 *  - it exposes the truthy accessor `(String) -> boolean`.
 *
 * Measured on 2.4.1: across all three dex files this signature matches exactly one
 * class, so the resolution is unambiguous rather than best-effort. If a future release
 * matches nothing, the hook installs nothing and the original behaviour stands.
 *
 * Only headers, ids and `class_data` are parsed - no instruction decoding, no register
 * analysis - so the cost is a few tens of milliseconds once per process start.
 */
internal object DexGateScanner {

    private const val MAP_DESCRIPTOR = "Ljava/util/Map;"
    private const val STRING_DESCRIPTOR = "Ljava/lang/String;"
    private const val BOOLEAN_DESCRIPTOR = "Z"
    private const val VOID_DESCRIPTOR = "V"
    private const val LONG_DESCRIPTOR = "J"

    private const val ENDIAN_CONSTANT = 0x12345678

    /**
     * Every class in [apks] matching the snapshot shape, as binary names.
     *
     * The strict pass also requires the class to be final and non-abstract; if that
     * finds nothing (a release that made the snapshot open or abstract), the loose pass
     * retries without those two flags rather than giving up.
     */
    fun findSnapshotClasses(apks: List<File>): List<String> {
        val strict = scanAll(apks, strict = true)
        if (strict.isNotEmpty()) return strict
        return scanAll(apks, strict = false)
    }

    private fun scanAll(apks: List<File>, strict: Boolean): List<String> {
        val found = LinkedHashSet<String>()
        for (apk in apks) {
            if (!apk.isFile) continue
            try {
                ZipFile(apk).use { zip ->
                    val names = ArrayList<String>()
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (entry.name.startsWith("classes") && entry.name.endsWith(".dex")) names.add(entry.name)
                    }
                    names.sort()
                    for (name in names) {
                        val bytes = zip.getInputStream(zip.getEntry(name)).use { it.readBytes() }
                        found.addAll(scanDex(bytes, strict))
                    }
                }
            } catch (_: Throwable) {
                // A split we cannot read simply contributes no candidates.
            }
        }
        return found.toList()
    }

    /** Descriptors of matching classes, converted to binary names (`Lq85;` -> `q85`). */
    private fun scanDex(b: ByteArray, strict: Boolean): List<String> {
        if (b.size < HEADER_SIZE) return emptyList()
        if (b[0] != 'd'.code.toByte() || b[1] != 'e'.code.toByte() || b[2] != 'x'.code.toByte()) return emptyList()
        if (u32(b, 40) != ENDIAN_CONSTANT) return emptyList()

        val stringIdsOff = u32(b, 60)
        val typeIdsOff = u32(b, 68)
        val protoIdsOff = u32(b, 76)
        val fieldIdsOff = u32(b, 84)
        val methodIdsOff = u32(b, 92)
        val classDefsSize = u32(b, 96)
        val classDefsOff = u32(b, 100)

        val out = ArrayList<String>()
        for (i in 0 until classDefsSize) {
            val base = classDefsOff + 32 * i
            if (base + 32 > b.size) break
            val classIdx = u32(b, base)
            val access = u32(b, base + 4)
            val classDataOff = u32(b, base + 24)
            if (classDataOff == 0 || classDataOff >= b.size) continue
            if (strict && (access and ACC_FINAL == 0 || access and ACC_ABSTRACT != 0)) continue

            val descriptor = descriptor(b, typeIdsOff, stringIdsOff, classIdx) ?: continue
            if (!looksLikeSnapshot(b, classDataOff, protoIdsOff, fieldIdsOff, methodIdsOff, typeIdsOff, stringIdsOff)) continue
            // `Lq85;` -> `q85`
            out.add(descriptor.removePrefix("L").removeSuffix(";").replace('/', '.'))
        }
        return out
    }

    /**
     * The three-part shape test. Reads the class's own field/method tables only; no
     * superclass walk, because R8 puts the snapshot's state on the class itself.
     */
    private fun looksLikeSnapshot(
        b: ByteArray,
        classDataOff: Int,
        protoIdsOff: Int,
        fieldIdsOff: Int,
        methodIdsOff: Int,
        typeIdsOff: Int,
        stringIdsOff: Int,
    ): Boolean {
        var p = classDataOff
        val staticFields = uleb(b, p).also { p = it.second }.first
        val instanceFields = uleb(b, p).also { p = it.second }.first
        val directMethods = uleb(b, p).also { p = it.second }.first
        val virtualMethods = uleb(b, p).also { p = it.second }.first
        if (staticFields + instanceFields == 0 || directMethods + virtualMethods == 0) return false

        var holdsMap = false
        var index = 0
        // static fields then instance fields; idx_diff restarts per list
        for (count in intArrayOf(staticFields, instanceFields)) {
            index = 0
            for (n in 0 until count) {
                val diff = uleb(b, p); p = diff.second
                val flags = uleb(b, p); p = flags.second
                index += diff.first
                val fieldBase = fieldIdsOff + 8 * index
                if (fieldBase + 8 > b.size) return false
                val typeIdx = u16(b, fieldBase + 2)
                if (descriptor(b, typeIdsOff, stringIdsOff, typeIdx) == MAP_DESCRIPTOR) holdsMap = true
            }
        }
        if (!holdsMap) return false

        var takesLongAndMap = false
        var isTruthyAccessor = false
        for (count in intArrayOf(directMethods, virtualMethods)) {
            index = 0
            for (n in 0 until count) {
                val diff = uleb(b, p); p = diff.second
                val flags = uleb(b, p); p = flags.second
                val codeOff = uleb(b, p); p = codeOff.second
                index += diff.first
                val methodBase = methodIdsOff + 8 * index
                if (methodBase + 8 > b.size) return false
                val protoIdx = u16(b, methodBase + 2)
                val name = stringAt(b, stringIdsOff, u32(b, methodBase + 4)) ?: continue
                val (returnType, params) = proto(b, protoIdsOff, typeIdsOff, stringIdsOff, protoIdx) ?: continue
                if (name == "<init>" && returnType == VOID_DESCRIPTOR &&
                    params.size == 2 && params[0] == LONG_DESCRIPTOR && params[1] == MAP_DESCRIPTOR
                ) {
                    takesLongAndMap = true
                }
                if (returnType == BOOLEAN_DESCRIPTOR && params.size == 1 && params[0] == STRING_DESCRIPTOR) {
                    isTruthyAccessor = true
                }
            }
        }
        return takesLongAndMap && isTruthyAccessor
    }

    // ---- dex primitives ---------------------------------------------------------------

    private const val HEADER_SIZE = 112
    private const val ACC_FINAL = 0x0010
    private const val ACC_ABSTRACT = 0x0400

    private fun u8(b: ByteArray, o: Int) = b[o].toInt() and 0xFF
    private fun u16(b: ByteArray, o: Int) = u8(b, o) or (u8(b, o + 1) shl 8)
    private fun u32(b: ByteArray, o: Int) =
        u8(b, o) or (u8(b, o + 1) shl 8) or (u8(b, o + 2) shl 16) or (u8(b, o + 3) shl 24)

    /** Unsigned LEB128 at [offset]; the returned int is the offset just past it. */
    private fun uleb(b: ByteArray, offset: Int): Pair<Int, Int> {
        var off = offset
        var result = 0
        var shift = 0
        while (off < b.size) {
            val byte = u8(b, off); off++
            result = result or ((byte and 0x7F) shl shift)
            if (byte and 0x80 == 0) break
            shift += 7
            if (shift > 28) break
        }
        return result to off
    }

    private fun descriptor(b: ByteArray, typeIdsOff: Int, stringIdsOff: Int, typeIdx: Int): String? {
        if (typeIdx < 0) return null
        val typeBase = typeIdsOff + 4 * typeIdx
        if (typeBase + 4 > b.size) return null
        return stringAt(b, stringIdsOff, u32(b, typeBase))
    }

    /** MUTF-8 string at [stringIdx]; descriptors are plain ASCII, so US-ASCII cannot mangle them. */
    private fun stringAt(b: ByteArray, stringIdsOff: Int, stringIdx: Int): String? {
        if (stringIdx < 0) return null
        val idBase = stringIdsOff + 4 * stringIdx
        if (idBase + 4 > b.size) return null
        var off = u32(b, idBase)
        val (_, next) = uleb(b, off)
        off = next
        val start = off
        while (off < b.size && b[off].toInt() != 0) off++
        if (off >= b.size) return null
        return String(b, start, off - start, Charsets.US_ASCII)
    }

    private fun proto(
        b: ByteArray,
        protoIdsOff: Int,
        typeIdsOff: Int,
        stringIdsOff: Int,
        protoIdx: Int,
    ): Pair<String, List<String>>? {
        val base = protoIdsOff + 12 * protoIdx
        if (base + 12 > b.size) return null
        val returnType = descriptor(b, typeIdsOff, stringIdsOff, u32(b, base + 4)) ?: return null
        val paramsOff = u32(b, base + 8)
        if (paramsOff == 0) return returnType to emptyList()
        val size = u32(b, paramsOff)
        if (size > 16) return null
        val params = ArrayList<String>(size)
        for (i in 0 until size) {
            val at = paramsOff + 4 + 2 * i
            if (at + 2 > b.size) return null
            params.add(descriptor(b, typeIdsOff, stringIdsOff, u16(b, at)) ?: return null)
        }
        return returnType to params
    }
}
