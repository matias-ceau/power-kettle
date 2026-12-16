package org.powerkettle.analysis

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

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

    private fun close(expected: Double, actual: Double): Boolean {
        if (expected.isNaN() || actual.isNaN()) return expected.isNaN() && actual.isNaN()
        return expected == actual || abs(actual - expected) <= 1e-9 + 1e-6 * abs(expected)
    }

    /**
     * Compares an `(N, k)` oracle array with a [Mat] element by element (the global tolerance, NaN
     * equals NaN). With [quaternion], each row matches when it equals the expected row or its
     * negative (q and -q are the same rotation). Only the rows for which [row] is true are compared.
     */
    fun assertMatClose(
        expected: NpyArray, actual: Mat, what: String, quaternion: Boolean = false, row: (Int) -> Boolean = { true },
    ) {
        if (expected.shape.size != 2 || expected.shape[0] != actual.rows || expected.shape[1] != actual.cols) {
            throw AssertionError("$what: expected shape ${expected.shape.toList()}, got ${actual.rows}x${actual.cols}")
        }
        val k = actual.cols
        for (i in 0 until actual.rows) {
            if (!row(i)) continue
            var plain = true
            var negated = quaternion
            for (j in 0 until k) {
                val e = expected.doubles[i * k + j]
                val a = actual.data[i * k + j]
                if (plain && !close(e, a)) plain = false
                if (negated && !close(e, -a)) negated = false
                if (!plain && !negated) {
                    throw AssertionError("$what: row $i col $j: expected $e, got $a")
                }
            }
        }
    }

    private fun isIntegerText(s: String) = s.none { it == '.' || it == 'e' || it == 'E' } && s != "NaN" && !s.endsWith("Infinity")

    /**
     * Deep comparison of a JSON value written by the Python oracle with the port's: the same
     * structure, object keys in the same order (except [skip]), strings, booleans, nulls and
     * integers exact, floats within the global tolerance; an integer never matches a float.
     */
    fun assertJsonClose(expected: JsonElement, actual: JsonElement, what: String, skip: Set<String> = setOf("algorithm_version")) {
        when (expected) {
            is JsonNull -> if (actual != JsonNull) throw AssertionError("$what: expected null, got $actual")
            is JsonObject -> {
                if (actual !is JsonObject) throw AssertionError("$what: expected an object, got $actual")
                val keys = expected.keys.filter { it !in skip }
                val got = actual.keys.filter { it !in skip }
                if (keys != got) throw AssertionError("$what: expected keys $keys, got $got")
                for (k in keys) assertJsonClose(expected[k]!!, actual[k]!!, "$what.$k", skip)
            }
            is JsonArray -> {
                if (actual !is JsonArray || actual.size != expected.size) {
                    throw AssertionError("$what: expected an array of ${expected.size}, got $actual")
                }
                for (i in expected.indices) assertJsonClose(expected[i], actual[i], "$what[$i]", skip)
            }
            is JsonPrimitive -> {
                if (actual !is JsonPrimitive || actual is JsonNull) throw AssertionError("$what: expected $expected, got $actual")
                val e = expected.content
                val a = actual.content
                when {
                    expected.isString || e == "true" || e == "false" ->
                        if (actual.isString != expected.isString || a != e) throw AssertionError("$what: expected $expected, got $actual")
                    actual.isString -> throw AssertionError("$what: expected $expected, got $actual")
                    isIntegerText(e) || isIntegerText(a) ->
                        if (!isIntegerText(e) || !isIntegerText(a) || e.toLong() != a.toLong()) {
                            throw AssertionError("$what: expected $e, got $a")
                        }
                    else -> assertClose(e.toDouble(), a.toDouble(), what)
                }
            }
        }
    }
}
