package org.powerkettle.analysis

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [tremorQuiet] (the rest decision, stopping after the first axis whose running RMS exceeds the
 * limit) equals `tremorRms(...) <= max` for every window and limit: the oracle's static windows of
 * restMinS or more and random windows (direct-DFT and chirp-z lengths, some holding NaN or
 * infinite values), each with limits at, one ulp around, below and above its RMS, and 0, ±inf, NaN.
 */
class TremorQuietTest {
    private val band = AnchorConfig().tremorBand

    private fun limits(rms: Double): List<Double> = listOf(
        rms, Math.nextDown(rms), Math.nextUp(rms), 0.5 * rms, 2.0 * rms, 0.0, -1.0, Double.POSITIVE_INFINITY,
        Double.NEGATIVE_INFINITY, Double.NaN, AnchorConfig().tremorRmsMax,
    )

    /** The decision against the full value, for every limit around the window's RMS; the number of comparisons. */
    private fun check(acc: Mat, fs: Double, what: String): Int {
        val rms = tremorRms(acc, fs, band)
        val twiddles = FftTwiddles()
        var n = 0
        for (max in limits(rms)) {
            assertEquals(rms <= max, tremorQuiet(acc, fs, band, max), "$what: rms $rms, max $max")
            assertEquals(rms <= max, tremorQuiet(acc, fs, band, max, twiddles), "$what: rms $rms, max $max (shared tables)")
            n++
        }
        return n
    }

    @Test
    fun decisionIsTheFullComparisonOnOracleWindows() {
        var windows = 0
        for (sc in Oracle.scenarios()) {
            val imu = scaleRun(scenarioRun(sc))
            val cfg = AnchorConfig()
            val static = staticMask(imu)
            val (starts, stops) = runs(static)
            for (r in starts.indices) {
                if (stops[r] - starts[r] < Math.ceil(cfg.restMinS * imu.fs - 1e-9).toInt()) continue
                check(imu.acc.slice(starts[r], stops[r]), imu.fs, "$sc [${starts[r]}, ${stops[r]})")
                windows++
            }
        }
        assertTrue(windows > 50, "$windows windows")
    }

    @Test
    fun decisionIsTheFullComparisonOnRandomWindows() {
        val rnd = java.util.Random(5)
        val fs = 400.0
        for (len in listOf(3, 10, 800, 2000, 3700, 5000, 9000)) {
            for (trial in 0 until 4) {
                // per-axis tremor amplitudes, so the running RMS crosses the limit after any axis
                val amp = DoubleArray(3) { 0.03 * rnd.nextDouble() }
                val acc = Mat(len, 3, DoubleArray(3 * len) { i -> (if (i % 3 == 2) G else 0.0) + amp[i % 3] * rnd.nextGaussian() })
                when (trial) {
                    2 -> acc.data[3 * (len / 2) + 1] = Double.NaN
                    3 -> acc.data[3 * (len / 3)] = Double.POSITIVE_INFINITY
                }
                check(acc, fs, "len $len trial $trial")
            }
        }
    }
}
