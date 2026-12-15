package org.powerkettle.analysis

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class OracleSmokeTest {
    @Test
    fun scenarioList() {
        val expected = setOf(
            "swings", "snatch_lr", "mixed_demo", "partial", "gap_bridged", "gap_pull",
            "clock_scale", "no_still",
        )
        assertTrue(Oracle.scenarios().containsAll(expected), "scenarios: ${Oracle.scenarios()}")
    }

    @Test
    fun imuShapeMatchesRecording() {
        val n = Oracle.json("swings", "recording.json").jsonObject["runs"]!!.jsonArray[0]
            .jsonObject["n"]!!.jsonPrimitive.int
        val acc = Oracle.npy("swings", "imu/acc.npy")
        assertContentEquals(intArrayOf(n, 3), acc.shape)
        assertEquals(n * 3, acc.doubles.size)
        assertContentEquals(intArrayOf(n), Oracle.npy("swings", "imu/t.npy").shape)
    }

    @Test
    fun validIsZeroOrOne() {
        val valid = Oracle.npy("gap_pull", "imu/valid.npy").doubles
        assertTrue(valid.all { it == 0.0 || it == 1.0 })
        assertTrue(valid.any { it == 0.0 }, "the gap must invalidate some samples")
    }

    @Test
    fun errorScenarioHoldsError() {
        val calibration = Oracle.json("no_still", "calibration.json").jsonObject
        assertTrue("error" in calibration)
    }

    @Test
    fun npyDtypes() {
        fun npy(descr: String, shape: String, body: ByteArray): ByteArray {
            var header = "{'descr': '$descr', 'fortran_order': False, 'shape': $shape, }"
            header += " ".repeat(63 - (10 + header.length) % 64) + "\n"
            val buf = ByteBuffer.allocate(10 + header.length + body.size).order(ByteOrder.LITTLE_ENDIAN)
            buf.put(byteArrayOf(0x93.toByte(), 'N'.code.toByte(), 'U'.code.toByte(), 'M'.code.toByte(),
                'P'.code.toByte(), 'Y'.code.toByte(), 1, 0))
            buf.putShort(header.length.toShort())
            buf.put(header.toByteArray(Charsets.US_ASCII)).put(body)
            return buf.array()
        }
        val i8 = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putLong(-3).putLong(1L shl 40).array()
        val a = NpyArray.parse(npy("<i8", "(2,)", i8))
        assertContentEquals(intArrayOf(2), a.shape)
        assertContentEquals(doubleArrayOf(-3.0, 1099511627776.0), a.doubles)
        val u1 = NpyArray.parse(npy("|u1", "(1, 3)", byteArrayOf(0, 1, -1)))
        assertContentEquals(intArrayOf(1, 3), u1.shape)
        assertContentEquals(doubleArrayOf(0.0, 1.0, 255.0), u1.doubles)
        val f8 = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putDouble(Double.NaN).array()
        val s = NpyArray.parse(npy("<f8", "()", f8))
        assertContentEquals(intArrayOf(), s.shape)
        assertTrue(s.doubles[0].isNaN())
    }

    @Test
    fun assertCloseTolerance() {
        Oracle.assertClose(Double.NaN, Double.NaN, "nan")
        Oracle.assertClose(1000.0, 1000.0009, "within 1e-6 relative")
        assertFailsWith<AssertionError> { Oracle.assertClose(1000.0, 1000.002, "outside") }
        assertFailsWith<AssertionError> { Oracle.assertClose(1.0, Double.NaN, "nan vs number") }
        Oracle.assertClose(0.0, 5e-10, "within absolute")
    }
}
