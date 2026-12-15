package com.locketx.module.hooks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Tests the dex shape scan against synthetic dex files.
 *
 * The real fixture (Locket 2.4.1) cannot live in this repository, so the target shape is
 * rebuilt here from the dex spec: a snapshot-like class plus decoys that each break one
 * clause of the signature. What this proves is that the parser reads ids, `class_data`
 * and protos correctly - the part that would silently return "no candidate" if it were
 * wrong, which is how a hook fails without any error.
 */
class DexGateScannerTest {

    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun findsOnlyTheSnapshotShapedClass() {
        val dex = dex(
            classes = listOf(
                // The target: (long, Map) ctor + Map field + (String)Z accessor, final.
                ClassSpec("Lq85;", access = FINAL, fieldType = "Ljava/util/Map;", truthy = true, longAndMap = true),
                // Decoy: same methods, but its state field is a String.
                ClassSpec("Lzz1;", access = FINAL, fieldType = "Ljava/lang/String;", truthy = true, longAndMap = true),
                // Decoy: right field and accessor, but the ctor takes a String.
                ClassSpec("Lzz2;", access = FINAL, fieldType = "Ljava/util/Map;", truthy = true, longAndMap = false),
                // Decoy: right field and ctor, but no (String)Z accessor.
                ClassSpec("Lzz3;", access = FINAL, fieldType = "Ljava/util/Map;", truthy = false, longAndMap = true),
                // Decoy: correct shape but abstract - the strict pass must skip it.
                ClassSpec("Lzz4;", access = 0x0001 or 0x0400, fieldType = "Ljava/util/Map;", truthy = true, longAndMap = true),
            ),
        )
        val apk = apkWith(dex)

        val found = DexGateScanner.findSnapshotClasses(listOf(apk))

        assertEquals(listOf("q85"), found)
    }

    @Test
    fun fallsBackToTheLoosePassWhenNothingIsFinal() {
        val dex = dex(
            classes = listOf(
                ClassSpec("Lopen1;", access = 0x0001 or 0x0400, fieldType = "Ljava/util/Map;", truthy = true, longAndMap = true),
            ),
        )
        val apk = apkWith(dex)

        assertEquals(listOf("open1"), DexGateScanner.findSnapshotClasses(listOf(apk)))
    }

    @Test
    fun returnsNothingForSomethingThatIsNotADex() {
        val apk = temporary.newFile("not-a-dex.apk")
        ZipOutputStream(apk.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("classes.dex"))
            zip.write(ByteArray(4096) { 0x41 })
            zip.closeEntry()
        }

        assertTrue(DexGateScanner.findSnapshotClasses(listOf(apk)).isEmpty())
    }

    // ==================================================================================
    // Synthetic dex
    // ==================================================================================

    private class Proto(val params: List<String>, val ret: String)
    private class FieldSpec(val owner: String, val type: String, val name: String)
    private class MethodSpec(val owner: String, val name: String, val proto: Proto)
    private class ClassSpec(
        val descriptor: String,
        val access: Int,
        val fieldType: String,
        val truthy: Boolean,
        val longAndMap: Boolean,
    )

    private val MAP = "Ljava/util/Map;"
    private val STRING = "Ljava/lang/String;"
    private val LONG = "J"
    private val BOOLEAN = "Z"
    private val VOID = "V"

    private fun dex(classes: List<ClassSpec>): ByteArray {
        val strings = ArrayList<String>()
        fun str(s: String): Int = strings.indexOf(s).takeIf { it >= 0 } ?: s.also { strings.add(it) }.let { strings.indexOf(it) }

        val types = ArrayList<String>()
        fun type(descriptor: String): Int {
            val at = types.indexOf(descriptor)
            return if (at >= 0) at else { types.add(descriptor); types.size - 1 }
        }

        // Types must exist before protos/fields reference them.
        type(MAP); type(STRING); type(LONG); type(BOOLEAN); type(VOID)
        classes.forEach { type(it.descriptor) }

        val protos = ArrayList<Proto>()
        fun proto(p: Proto): Int {
            val at = protos.indexOfFirst { it.params == p.params && it.ret == p.ret }
            return if (at >= 0) at else { protos.add(p); protos.size - 1 }
        }
        val ctorProto = Proto(listOf(LONG, MAP), VOID)
        val truthyProto = Proto(listOf(STRING), BOOLEAN)

        val fields = ArrayList<FieldSpec>()
        val methods = ArrayList<MethodSpec>()
        for (spec in classes) {
            fields.add(FieldSpec(spec.descriptor, spec.fieldType, "b"))
            val ctorIdx = proto(if (spec.longAndMap) ctorProto else Proto(listOf(STRING), VOID))
            methods.add(MethodSpec(spec.descriptor, "<init>", protos[ctorIdx]))
            if (spec.truthy) {
                val truthyIdx = proto(truthyProto)
                methods.add(MethodSpec(spec.descriptor, "a", protos[truthyIdx]))
            }
        }

        // Every descriptor/name the tables point at has to be in the string pool.
        for (t in types) str(t)
        for (f in fields) str(f.name)
        for (m in methods) str(m.name)

        val headerSize = 112
        val stringIdsOff = headerSize
        val typeIdsOff = stringIdsOff + 4 * strings.size
        val protoIdsOff = typeIdsOff + 4 * types.size
        val fieldIdsOff = protoIdsOff + 12 * protos.size
        val methodIdsOff = fieldIdsOff + 8 * fields.size
        val classDefsOff = methodIdsOff + 8 * methods.size

        // Trailing data section: proto type_lists, then string data, then class_data.
        var cursor = classDefsOff + 32 * classes.size
        val paramsOff = IntArray(protos.size)
        for (i in protos.indices) {
            val proto = protos[i]
            if (proto.params.isEmpty()) continue
            paramsOff[i] = cursor
            cursor += 4 + 2 * proto.params.size
            cursor = align4(cursor)
        }
        val stringDataOff = IntArray(strings.size)
        val stringData = ByteArrayOutputStream()
        val dataBase = cursor
        for (i in strings.indices) {
            stringDataOff[i] = dataBase + stringData.size()
            stringData.write(strings[i].length)      // uleb128, all names here are < 128 bytes
            stringData.write(strings[i].toByteArray(Charsets.US_ASCII))
            stringData.write(0)
        }
        cursor = dataBase + stringData.size()

        val classDataOff = IntArray(classes.size)
        val classData = ByteArrayOutputStream()
        for (i in classes.indices) {
            classDataOff[i] = cursor + classData.size()
            val spec = classes[i]
            classData.write(0)                                   // static fields
            classData.write(1)                                   // instance fields
            val ownMethods = methods.withIndex().filter { it.value.owner == spec.descriptor }
            val direct = ownMethods.size
            classData.write(direct)                              // direct methods
            classData.write(0)                                   // virtual methods
            // one instance field: idx_diff (absolute, since it is first), access flags
            classData.write(fields.indexOfFirst { it.owner == spec.descriptor })
            classData.write(0x11)
            var previousMethod = 0
            for ((index, method) in ownMethods) {
                val absolute = methods.indexOf(method)
                classData.write(absolute - previousMethod)
                previousMethod = absolute
                classData.write(0x01)                            // access flags
                classData.write(0)                               // code_off
            }
        }
        cursor += classData.size()

        val out = ByteArray(cursor)
        // header
        out[0] = 'd'.code.toByte(); out[1] = 'e'.code.toByte(); out[2] = 'x'.code.toByte(); out[3] = '\n'.code.toByte()
        out[4] = '0'.code.toByte(); out[5] = '3'.code.toByte(); out[6] = '5'.code.toByte(); out[7] = 0
        put32(out, 32, cursor)          // file_size
        put32(out, 36, headerSize)      // header_size
        put32(out, 40, 0x12345678)      // endian_tag
        put32(out, 56, strings.size); put32(out, 60, stringIdsOff)
        put32(out, 64, types.size); put32(out, 68, typeIdsOff)
        put32(out, 72, protos.size); put32(out, 76, protoIdsOff)
        put32(out, 80, fields.size); put32(out, 84, fieldIdsOff)
        put32(out, 88, methods.size); put32(out, 92, methodIdsOff)
        put32(out, 96, classes.size); put32(out, 100, classDefsOff)

        for (i in strings.indices) put32(out, stringIdsOff + 4 * i, stringDataOff[i])
        for (i in types.indices) put32(out, typeIdsOff + 4 * i, strings.indexOf(types[i]))
        for (i in protos.indices) {
            val base = protoIdsOff + 12 * i
            put32(out, base, strings.indexOf(protos[i].ret))     // shorty: unused by the scanner
            put32(out, base + 4, types.indexOf(protos[i].ret))
            put32(out, base + 8, paramsOff[i])
            if (protos[i].params.isNotEmpty()) {
                put32(out, paramsOff[i], protos[i].params.size)
                protos[i].params.forEachIndexed { k, p ->
                    put16(out, paramsOff[i] + 4 + 2 * k, types.indexOf(p))
                }
            }
        }
        for (i in fields.indices) {
            val base = fieldIdsOff + 8 * i
            put16(out, base, types.indexOf(fields[i].owner))
            put16(out, base + 2, types.indexOf(fields[i].type))
            put32(out, base + 4, strings.indexOf(fields[i].name))
        }
        for (i in methods.indices) {
            val base = methodIdsOff + 8 * i
            put16(out, base, types.indexOf(methods[i].owner))
            put16(out, base + 2, protos.indexOfFirst { it.params == methods[i].proto.params && it.ret == methods[i].proto.ret })
            put32(out, base + 4, strings.indexOf(methods[i].name))
        }
        for (i in classes.indices) {
            val base = classDefsOff + 32 * i
            put32(out, base, types.indexOf(classes[i].descriptor))
            put32(out, base + 4, classes[i].access)
            put32(out, base + 24, classDataOff[i])
        }
        stringData.toByteArray().copyInto(out, dataBase)
        classData.toByteArray().copyInto(out, classDataOff[0])
        return out
    }

    private fun apkWith(dex: ByteArray): File {
        val apk = temporary.newFile("locket-${System.nanoTime()}.apk")
        ZipOutputStream(apk.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("classes.dex"))
            zip.write(dex)
            zip.closeEntry()
        }
        return apk
    }

    private fun align4(value: Int) = (value + 3) and 3.inv()

    private fun put16(target: ByteArray, at: Int, value: Int) {
        target[at] = (value and 0xFF).toByte()
        target[at + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun put32(target: ByteArray, at: Int, value: Int) {
        put16(target, at, value and 0xFFFF)
        put16(target, at + 2, (value ushr 16) and 0xFFFF)
    }

    private companion object {
        const val FINAL = 0x0001 or 0x0010
    }
}
