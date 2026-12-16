package org.powerkettle.analysis

import kotlin.math.PI
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private fun makeRun(
    indices: List<Long>,
    raw: List<IntArray>? = null,
    gaps: List<Pair<Long, Long>> = emptyList(),
    rateHz: Double = 400.0,
    accG: Int = 16,
    gyroDps: Int = 2000,
): Run {
    val flat = ShortArray(indices.size * 6)
    if (raw != null) for ((i, r) in raw.withIndex()) for (j in 0 until 6) flat[6 * i + j] = r[j].toShort()
    return Run(indices.toLongArray(), flat, gaps, emptyList(), rateHz, accG, gyroDps)
}

private fun relClose(exp: Double, act: Double, rel: Double = 1e-12) =
    kotlin.math.abs(exp - act) <= rel * kotlin.math.abs(exp)

class ImuTest {
    @Test
    fun acc_scale_16g() {
        val d = scaleRun(makeRun(listOf(0, 1), raw = listOf(intArrayOf(2048, 0, 0, 0, 0, 0), IntArray(6))))
        assertTrue(relClose(G, d.acc[0, 0]))
        assertEquals(2, d.acc.rows); assertEquals(3, d.acc.cols)
        assertEquals(2, d.gyro.rows); assertEquals(3, d.gyro.cols)
    }

    @Test
    fun gyro_scale_2000dps() {
        val d = scaleRun(makeRun(listOf(0), raw = listOf(intArrayOf(0, 0, 0, 16384, 0, 0))))
        assertTrue(relClose(Math.toRadians(1000.0), d.gyro[0, 0]))
    }

    @Test
    fun gap_fills_nan_and_invalidates_neighbours() {
        val idx = (0L until 19L).toList() + (50L until 69L).toList()
        val d = scaleRun(makeRun(idx, raw = idx.map { IntArray(6) { 1 } }, gaps = listOf(Pair(18L, 50L))))
        assertEquals(69, d.t.size)
        assertEquals(0L, d.firstIndex)
        for (i in 19 until 50) for (j in 0 until 3) {
            assertTrue(d.acc[i, j].isNaN() && d.gyro[i, j].isNaN())
            assertFalse(d.saturated[i])
        }
        for (i in 17 until 52) assertFalse(d.valid[i], "valid[$i]")
        for (i in 0 until 17) assertTrue(d.valid[i], "valid[$i]")
        for (i in 52 until 69) assertTrue(d.valid[i], "valid[$i]")
    }

    @Test
    fun time_axis_uses_rate_and_first_index() {
        val d = scaleRun(makeRun(listOf(10, 11, 12), rateHz = 402.0))
        assertEquals(10L, d.firstIndex)
        assertEquals(0.0, d.t[0])
        assertEquals(1.0 / 402, d.t[1])
        assertEquals(402.0, d.fs)
    }

    @Test
    fun saturation_flag() {
        val raw = MutableList(6) { IntArray(6) }
        raw[1][1] = -32768
        raw[2][2] = 32767
        raw[3][3] = -32768 // gyro: the rate is clipped too
        raw[4][5] = 32767
        raw[5][4] = 32766
        val d = scaleRun(makeRun((0L until 6L).toList(), raw = raw))
        assertContentEquals(booleanArrayOf(false, true, true, true, true, false), d.saturated)
    }

    @Test
    fun other_ranges() {
        val d = scaleRun(makeRun(listOf(0), raw = listOf(intArrayOf(16384, 0, 0, 0, 0, 16384)), accG = 8, gyroDps = 1000))
        assertTrue(relClose(4 * G, d.acc[0, 0]))
        assertTrue(relClose(Math.toRadians(500.0), d.gyro[0, 2]))
        assertEquals(PI, Math.toRadians(180.0), 1e-15)
    }

    @Test
    fun gap_guard_clamps_at_the_ends_and_empty_run() {
        // a gap right at the start/end of the grid must not index outside it
        val d = scaleRun(makeRun(listOf(0, 1, 5, 6), gaps = listOf(Pair(1L, 5L))))
        assertContentEquals(BooleanArray(7), d.valid) // lo clamps to 0, hi to n
        val e = scaleRun(makeRun(emptyList()))
        assertEquals(0, e.t.size)
        assertEquals(0, e.acc.rows)
    }
}
