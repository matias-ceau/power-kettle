package org.powerkettle.analysis

import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min

const val G = 9.80665 // m/s^2
const val GAP_GUARD_SAMPLES = 2 // samples marked invalid on each side of a gap
private const val FULL_SCALE = 32768.0
private const val INT16_MIN: Short = -32768
private const val INT16_MAX: Short = 32767

/** A raw [Run] scaled to SI on a uniform sample grid (port of `imu.py`). */
class ImuData(
    /** (N,) s, (index - firstIndex) / fs. */
    val t: DoubleArray,
    /** (N, 3) m/s^2 (specific force); NaN where a sample is missing. */
    val acc: Mat,
    /** (N, 3) rad/s; NaN where a sample is missing. */
    val gyro: Mat,
    /** Sample present and not within the guard of a gap. */
    val valid: BooleanArray,
    /** Any axis (accelerometer or gyro) at an int16 limit. */
    val saturated: BooleanArray,
    /** Sample rate, Hz. */
    val fs: Double,
    /** Sensor sample_index of row 0. */
    val firstIndex: Long,
)

/** Scales a run (an empty run gives an empty [ImuData]). */
fun scaleRun(run: Run): ImuData {
    if (run.n == 0) {
        return ImuData(DoubleArray(0), Mat(0, 3), Mat(0, 3), BooleanArray(0), BooleanArray(0), run.rateHz, 0L)
    }
    val first = run.sampleIndex[0]
    val n = (run.sampleIndex[run.n - 1] - first + 1).toInt()
    val acc = Mat.nan(n, 3)
    val gyro = Mat.nan(n, 3)
    val valid = BooleanArray(n)
    val saturated = BooleanArray(n)

    val accScale = run.accRangeG * G / FULL_SCALE
    val gyroScale = run.gyroRangeDps / FULL_SCALE * PI / 180.0
    val raw = run.raw
    for (r in 0 until run.n) {
        val row = (run.sampleIndex[r] - first).toInt()
        var sat = false
        for (j in 0 until 6) {
            val c = raw[6 * r + j]
            if (c == INT16_MIN || c == INT16_MAX) sat = true
            if (j < 3) acc[row, j] = c.toDouble() * accScale else gyro[row, j - 3] = c.toDouble() * gyroScale
        }
        valid[row] = true
        saturated[row] = sat
    }

    for ((lastBefore, firstAfter) in run.gaps) {
        val lo = max(0L, lastBefore - first - (GAP_GUARD_SAMPLES - 1))
        val hi = min(n.toLong(), firstAfter - first + GAP_GUARD_SAMPLES)
        for (i in lo.toInt() until hi.toInt()) valid[i] = false
    }

    val t = DoubleArray(n) { it.toDouble() / run.rateHz }
    return ImuData(t, acc, gyro, valid, saturated, run.rateHz, first)
}
