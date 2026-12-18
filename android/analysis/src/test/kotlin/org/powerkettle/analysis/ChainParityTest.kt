package org.powerkettle.analysis

import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.powerkettle.analysis.bench.Benchmark

/**
 * The batch's lean chain (`batchMotion`: omegaW from the bias pieces, a_com with alpha per row,
 * the |f| gate on the accelerometer, the chain's stretches reused per set, v / pos / P integrated
 * once) against the public one (`motionStages`, a full [Motion], then [sessionResult]): the same
 * result bit for bit (summary JSON, every rep double, flag and path value), with no tolerance. The
 * oracle compares each chain with Python within a tolerance only; this pins them to each other.
 */
class ChainParityTest {
    @TestFactory
    fun leanChainIsTheMotionStagesChain(): List<DynamicTest> = Oracle.scenarios().map { sc ->
        DynamicTest.dynamicTest(sc) { assertChainsAgree(scenarioRun(sc), sc) }
    }

    /**
     * The 30-minute tiles of the speed check (the bench's clip), plain and with unbridged gaps. Tag
     * `slow-parity` (run by `slowTest`, in a heap of its own): the reference chain keeps a whole
     * [Motion] alive, which the phone-sized heap of the timing tests does not hold.
     */
    @Test
    @Tag("slow-parity")
    fun thirtyMinuteTilesAgree() {
        val clip = scenarioRun("mixed_demo")
        assertChainsAgree(Benchmark.tile(clip, 30.0), "30 min")
        val gapped = Benchmark.tileWithGaps(clip, 30.0, Benchmark.descentRow(clip))
        assertEquals(6, gapped.gaps.size)
        assertChainsAgree(gapped, "30 min, gaps")
    }

    companion object {
        /** [analyseRun] and the [motionStages] chain on [run]: both throw the same error, or agree exactly. */
        fun assertChainsAgree(run: Run, what: String) {
            val lean = catching { analyseRun(run) }
            val full = catching { fullChain(run) }
            assertEquals(full.exceptionOrNull()?.message, lean.exceptionOrNull()?.message, "$what: error")
            assertEquals(full.exceptionOrNull()?.javaClass, lean.exceptionOrNull()?.javaClass, "$what: error type")
            val want = full.getOrNull() ?: return
            assertSameResult(want, lean.getOrThrow(), what)
        }

        /** [block]'s result or its exception (not an Error: an OutOfMemoryError fails the test). */
        private fun <T> catching(block: () -> T): Result<T> = try {
            Result.success(block())
        } catch (e: Exception) {
            Result.failure(e)
        }

        /** [analyseRun] through the public chain: [calibrateRun], [motionStages], [sessionResult]. */
        private fun fullChain(run: Run): SessionResult {
            val bell = BellProfile()
            val cfg = AnalysisConfig()
            val (calib, imu, warnings) = calibrateRun(scaleRun(run), bell, cfg.calibration, null)
            if (!run.rateEstimated) warnings.add(WARN_NOMINAL_RATE)
            return sessionResult(imu, calib, motionStages(imu, calib, bell, cfg), warnings, cfg, null, bell)
        }

        private fun bits(x: Double) = x.toRawBits()

        private fun assertSameResult(want: SessionResult, got: SessionResult, what: String) {
            assertEquals(want.summary(), got.summary(), "$what: summary")
            assertEquals(want.t.map(::bits), got.t.map(::bits), "$what: t")
            val wr = want.sets.flatMap { it.reps }
            val gr = got.sets.flatMap { it.reps }
            assertEquals(wr.size, gr.size, "$what: reps")
            for ((k, p) in wr.zip(gr).withIndex()) {
                val (a, b) = p
                val w = "$what rep $k"
                assertEquals(listOf(a.iLow, a.iTop, a.iTopEnd, a.iEnd), listOf(b.iLow, b.iTop, b.iTopEnd, b.iEnd), "$w: rows")
                assertEquals(a.kind to a.hand, b.kind to b.hand, "$w: kind")
                assertEquals(a.flags, b.flags, "$w: flags")
                assertEquals(
                    listOf(a.confidence, a.powerW, a.peakPowerW, a.peakVelocityMs, a.workConJ, a.workEccJ, a.apexM, a.conDurationS, a.cycleS).map(::bits),
                    listOf(b.confidence, b.powerW, b.peakPowerW, b.peakVelocityMs, b.workConJ, b.workEccJ, b.apexM, b.conDurationS, b.cycleS).map(::bits),
                    "$w: metrics",
                )
                assertEquals(a.features.mapValues { bits(it.value) }, b.features.mapValues { bits(it.value) }, "$w: features")
                val pa = a.path
                val pb = b.path
                assertEquals(pa == null, pb == null, "$w: path present")
                if (pa != null && pb != null) {
                    assertEquals(pa.rows to pa.cols, pb.rows to pb.cols, "$w: path shape")
                    assertTrue(pa.data.map(::bits) == pb.data.map(::bits), "$w: path values")
                }
            }
        }
    }
}
