package org.powerkettle.analysis

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * An `.npy` array read into doubles, C order. `bool` / `uint8` and integer arrays are widened
 * to double (exact for the values the oracle writes).
 */
class NpyArray(val shape: IntArray, val doubles: DoubleArray) {
    companion object {
        private val MAGIC = byteArrayOf(0x93.toByte(), 'N'.code.toByte(), 'U'.code.toByte(),
            'M'.code.toByte(), 'P'.code.toByte(), 'Y'.code.toByte())

        /** Parses a format version 1.0 `.npy` file holding `<f8`, `<i8` or `|u1` in C order. */
        fun parse(bytes: ByteArray): NpyArray {
            require(bytes.size >= 10 && (0 until 6).all { bytes[it] == MAGIC[it] }) { "not an .npy file" }
            require(bytes[6].toInt() == 1 && bytes[7].toInt() == 0) {
                "unsupported .npy version ${bytes[6]}.${bytes[7]}"
            }
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val headerLen = buf.getShort(8).toInt() and 0xFFFF
            val header = String(bytes, 10, headerLen, Charsets.US_ASCII)
            val descr = Regex("'descr':\\s*'([^']*)'").find(header)?.groupValues?.get(1)
                ?: error("no descr in .npy header: $header")
            require(Regex("'fortran_order':\\s*False").containsMatchIn(header)) {
                "Fortran order is not supported: $header"
            }
            val shapeText = Regex("'shape':\\s*\\(([^)]*)\\)").find(header)?.groupValues?.get(1)
                ?: error("no shape in .npy header: $header")
            val shape = shapeText.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                .map { it.toInt() }.toIntArray()
            val count = shape.fold(1) { a, b -> a * b }
            val start = 10 + headerLen
            val data = DoubleArray(count)
            when (descr) {
                "<f8" -> for (i in 0 until count) data[i] = buf.getDouble(start + 8 * i)
                "<i8" -> for (i in 0 until count) data[i] = buf.getLong(start + 8 * i).toDouble()
                "|u1", "|b1" -> for (i in 0 until count) data[i] = (bytes[start + i].toInt() and 0xFF).toDouble()
                else -> error("unsupported .npy dtype $descr")
            }
            return NpyArray(shape, data)
        }
    }
}

/** The fixtures written by `tests/oracle/make_oracle.py` (see its docstring) and how to compare. */
object Oracle {
    /** The fixture directory (`-Doracle.dir=...`, set by the Gradle test task). */
    val dir: File by lazy {
        val path = System.getProperty("oracle.dir") ?: error("system property oracle.dir is not set")
        File(path).also { check(it.isDirectory) { "oracle directory $it does not exist" } }
    }

    /** The scenario names, sorted. */
    fun scenarios(): List<String> =
        dir.listFiles { f -> f.isDirectory }!!.map { it.name }.sorted()

    fun npy(scenario: String, path: String): NpyArray =
        NpyArray.parse(File(File(dir, scenario), path).readBytes())

    fun json(scenario: String, path: String): JsonElement =
        Json.parseToJsonElement(File(File(dir, scenario), path).readText(Charsets.UTF_8))

    /**
     * Float comparison of the port against the oracle: `|k - p| <= 1e-9 + 1e-6 |p|` with `p` the
     * Python value `expected`; NaN equals NaN.
     */
    fun assertClose(expected: Double, actual: Double, what: String) {
        if (expected.isNaN() || actual.isNaN()) {
            if (expected.isNaN() != actual.isNaN()) throw AssertionError("$what: expected $expected, got $actual")
            return
        }
        if (expected == actual) return // also equal infinities
        if (!(abs(actual - expected) <= 1e-9 + 1e-6 * abs(expected))) {
            throw AssertionError("$what: expected $expected, got $actual")
        }
    }
}
