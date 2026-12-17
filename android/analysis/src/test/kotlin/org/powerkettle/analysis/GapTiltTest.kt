package org.powerkettle.analysis

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag
import org.powerkettle.analysis.bench.Benchmark

/**
 * The gap tilt correction's iterations on the orientation alone (every gap region closed by a
 * static window: the estimate reads the orientation and the measured acceleration only) add, at
 * every iteration, exactly the resets the full chain re-run per iteration adds, and give the same
 * final chain (batch: [analyseRun] is in the identity dump and [ChainParityTest]; live windows:
 * [motionStagesWith] against its forced full-chain loop, every [Motion] array bit for bit). With a
 * region still open, the chain is re-run per iteration as before: there the tests check only that
 * the dispatch takes that path (the forced and chosen runs are then the same loop).
 */
class GapTiltTest {
    private val cfg = AnalysisConfig()

    /** Each iteration's resets of [imu]: the batch's choice against the full chain, bit for bit. */
    private fun assertSameResets(imu: ImuData, calib: Calibration, what: String): List<Map<Int, DoubleArray>> {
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

    private fun bits(x: DoubleArray) = x.map { it.toRawBits() }

    /** [motionStagesWith] (the live windows' chain) with the chosen path against the forced full-chain loop, bit for bit. */
    private fun assertSameMotion(imu: ImuData, calib: Calibration, what: String) {
        val full = motionStagesWith(imu, calib, BellProfile(), cfg, null, null, false, GAP_TILT_MAX_ITER, probe = TiltProbe(fullChain = true))
        val chosen = motionStagesWith(imu, calib, BellProfile(), cfg, null, null, false, GAP_TILT_MAX_ITER)
        assertEquals(bits(full.q.data), bits(chosen.q.data), "$what: q")
        assertEquals(bits(full.bias.data), bits(chosen.bias.data), "$what: bias")
        assertEquals(bits(full.kin.aCom.data), bits(chosen.kin.aCom.data), "$what: aCom")
        assertEquals(full.rawAnchors, chosen.rawAnchors, "$what: raw anchors")
        assertEquals(full.anchors, chosen.anchors, "$what: anchors")
        assertEquals(full.stretches.map { bits(it.forward) + it.s0 + it.s1 }, chosen.stretches.map { bits(it.forward) + it.s0 + it.s1 }, "$what: stretches")
        assertEquals(bits(full.v.data), bits(chosen.v.data), "$what: v")
        assertEquals(bits(full.pos.data), bits(chosen.pos.data), "$what: pos")
        assertEquals(bits(full.P), bits(chosen.P), "$what: P")
        assertEquals(full.suspect.toList(), chosen.suspect.toList(), "$what: suspect")
        assertEquals(full.suspectOpen, chosen.suspectOpen, "$what: suspectOpen")
    }

    /** (calibration, scaled and corrected data) of [run], null without a still window. */
    private fun calibrated(run: Run): Pair<Calibration, ImuData>? = try {
        calibrateRun(scaleRun(run), BellProfile(), cfg.calibration).let { it.first to it.second }
    } catch (e: CalibrationError) {
        null
    }

    private fun regionsOf(imu: ImuData, calib: Calibration) =
        gapRegions(imu, minOf(calib.still.first, imu.t.size - 1), staticMask(imu))

    @Test
    fun orientationOnlyIterationsAddTheFullChainsResets() {
        var closedWithResets = 0
        var open = 0
        for (sc in Oracle.scenarios()) {
            val (calib, imu) = calibrated(scenarioRun(sc)) ?: continue
            if (regionsOf(imu, calib).isEmpty()) continue
            val full = assertSameResets(imu, calib, sc)
            assertSameMotion(imu, calib, sc)
            if (gapRegionsClosed(imu, calib, cfg)) {
                if (full.isNotEmpty()) closedWithResets++
            } else {
                open++ // the dispatch kept the full chain (no orientation-only path to compare)
            }
        }
        assertTrue(closedWithResets > 0, "no scenario with closed gap regions and a correction")
        assertTrue(open > 0, "no scenario with an open gap region (gap_open_end)")
    }

    /**
     * Regions on both sides of the calibration window in one run, all closed: `gap_before_calibration`
     * (a gap before its still window: integrated backwards) followed by four minutes of the bench
     * clip with an unbridged gap mid-descent every 1.5 minutes (after it: forwards).
     */
    @Test
    fun regionsBeforeAndAfterTheCalibrationWindow() {
        val a = scenarioRun("gap_before_calibration")
        val clip = scenarioRun("mixed_demo")
        val b = Benchmark.tileWithGaps(clip, 4.0, Benchmark.descentRow(clip), everyMinutes = 1.5)
        assertEquals(a.rateHz, b.rateHz)
        assertEquals(a.accRangeG, b.accRangeG)
        assertEquals(a.gyroRangeDps, b.gyroRangeDps)
        val shift = a.sampleIndex[a.n - 1] + 1 - b.sampleIndex[0]
        val run = Run(
            a.sampleIndex + LongArray(b.n) { b.sampleIndex[it] + shift }, ShortArray(a.raw.size + b.raw.size).also {
                a.raw.copyInto(it)
                b.raw.copyInto(it, a.raw.size)
            },
            a.gaps + b.gaps.map { (x, y) -> x + shift to y + shift }, emptyList(), a.rateHz, a.accRangeG, a.gyroRangeDps,
            a.rateEstimated,
        )
        val (calib, imu) = calibrated(run)!!
        val regions = regionsOf(imu, calib)
        val s0 = calib.still.first
        assertTrue(regions.any { it.first < s0 } && regions.any { it.first > s0 }, "regions $regions around s0 $s0")
        assertTrue(gapRegionsClosed(imu, calib, cfg), "regions $regions")
        val full = assertSameResets(imu, calib, "both sides")
        assertTrue(full.isNotEmpty() && full[0].keys.any { it < s0 } && full[0].keys.any { it > s0 }, "resets ${full.map { it.keys }}")
        assertSameMotion(imu, calib, "both sides")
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

/**
 * [OrientationPrep.integrateRows] gives, on any rows, the doubles of the whole integration with the
 * same resets: on every oracle scenario with unbridged gaps (resets after and before the
 * calibration window), rows around each restart, across s0, at the ends and at random.
 */
class IntegrateRowsTest {
    @Test
    fun rowsAreThoseOfTheWholeIntegration() {
        val rnd = java.util.Random(3)
        var checked = 0
        var backward = 0 // scenarios with a reset before the calibration window (integrated backwards)
        var forward = 0
        for (sc in Oracle.scenarios()) {
            val run = scenarioRun(sc)
            val (calib, imu) = try {
                calibrateRun(scaleRun(run), BellProfile(), AnalysisConfig().calibration)
            } catch (e: CalibrationError) {
                continue
            }
            val n = imu.t.size
            val static = staticMask(imu)
            val s0 = minOf(calib.still.first, n - 1)
            val regions = gapRegions(imu, s0, static)
            if (regions.isEmpty()) continue
            if (regions.any { it.first < s0 }) backward++
            if (regions.any { it.first > s0 }) forward++
            val prep = OrientationPrep(imu, calib, static)
            val plain = prep.integrate(null).first
            // a tilted orientation at every restart, as the gap tilt correction sets
            val tilt = Quat.fromAxisAngle(doubleArrayOf(1.0, 0.0, 0.0), 0.05)
            val resets = regions.associate { (restart, _, _) -> restart to Quat.mul(tilt, plain.row(restart)) }
            val full = prep.integrate(resets).first
            val spans = ArrayList<IntRange>()
            for ((restart, lo, hi) in regions) {
                spans.add(restart..minOf(n - 1, hi + 40))
                spans.add(maxOf(0, lo - 40)..restart)
                spans.add(maxOf(0, restart - 1)..minOf(n - 1, restart + 1))
            }
            spans.add(maxOf(0, s0 - 30)..minOf(n - 1, s0 + 30))
            spans.add(0..0)
            spans.add(n - 1..n - 1)
            repeat(20) { val a = rnd.nextInt(n); spans.add(a..minOf(n - 1, a + rnd.nextInt(2000))) }
            for (span in spans) {
                val q = Mat(n, 4, DoubleArray(4 * n) { Double.NaN })
                prep.integrateRows(q, resets, span.first, span.last)
                for (i in span) for (c in 0 until 4) {
                    assertEquals(full[i, c].toRawBits(), q[i, c].toRawBits(), "$sc rows $span: row $i col $c")
                }
                checked++
            }
        }
        assertTrue(checked > 50, "$checked spans")
        assertTrue(backward > 0 && forward > 0, "scenarios with resets before / after s0: $backward / $forward")
    }
}
