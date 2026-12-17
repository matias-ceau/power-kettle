package org.powerkettle.analysis

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag
import org.powerkettle.analysis.bench.Benchmark

/**
 * The gap tilt correction's iterations on the orientation alone (every gap region closed by a
 * static window: the estimate reads the orientation and the measured acceleration only) add, at
 * every iteration, exactly the resets the full chain re-run per iteration adds; with a region
 * still open, the chain is re-run per iteration as before (the estimate reads its anchors).
 */
class GapTiltTest {
    /** Each iteration's resets of [imu]: the batch's choice against the full chain, bit for bit. */
    private fun assertSameResets(imu: ImuData, calib: Calibration, what: String): List<Map<Int, DoubleArray>> {
        val cfg = AnalysisConfig()
        val full = gapTiltResets(imu, calib, cfg, fullChain = true)
        val chosen = gapTiltResets(imu, calib, cfg, fullChain = false)
        assertEquals(full.size, chosen.size, "$what: iterations that added resets")
        for ((k, want) in full.withIndex()) {
            val got = chosen[k]
            assertEquals(want.keys.toList(), got.keys.toList(), "$what: iteration $k restarts")
            for ((row, q) in want) {
                assertEquals(q.map { it.toRawBits() }, got.getValue(row).map { it.toRawBits() }, "$what: iteration $k, reset at $row")
            }
        }
        return full
    }

    @Test
    fun orientationOnlyIterationsAddTheFullChainsResets() {
        var closedWithResets = 0
        var open = 0
        for (sc in Oracle.scenarios()) {
            val run = scenarioRun(sc)
            val (calib, imu) = try {
                calibrateRun(scaleRun(run), BellProfile(), AnalysisConfig().calibration)
            } catch (e: CalibrationError) {
                continue
            }
            if (gapRegions(imu, minOf(calib.still.first, imu.t.size - 1), staticMask(imu)).isEmpty()) continue
            val full = assertSameResets(imu, calib, sc)
            if (gapRegionsClosed(imu, calib, AnalysisConfig())) {
                if (full.isNotEmpty()) closedWithResets++
            } else {
                open++
            }
        }
        // both paths are exercised: closed regions with corrections, and an open region (gap_open_end)
        assertTrue(closedWithResets > 0, "no scenario with closed gap regions and a correction")
        assertTrue(open > 0, "no scenario with an open gap region")
    }

    /** The speed check's 30-minute tile with an unbridged gap every 5 minutes (slow-parity: four chains). */
    @Test
    @Tag("slow-parity")
    fun thirtyMinuteTileWithGaps() {
        val clip = scenarioRun("mixed_demo")
        val run = Benchmark.tileWithGaps(clip, 30.0, Benchmark.descentRow(clip))
        val (calib, imu) = calibrateRun(scaleRun(run), BellProfile(), AnalysisConfig().calibration)
        assertTrue(gapRegionsClosed(imu, calib, AnalysisConfig()))
        assertTrue(assertSameResets(imu, calib, "30 min, gaps").isNotEmpty())
    }
}
