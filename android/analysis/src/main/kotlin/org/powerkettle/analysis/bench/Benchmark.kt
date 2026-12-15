package org.powerkettle.analysis.bench

import kotlin.math.ceil
import org.powerkettle.analysis.AnalysisConfig
import org.powerkettle.analysis.BellProfile
import org.powerkettle.analysis.Run
import org.powerkettle.analysis.SessionResult
import org.powerkettle.analysis.WARN_NOMINAL_RATE
import org.powerkettle.analysis.calibrateRun
import org.powerkettle.analysis.motionStages
import org.powerkettle.analysis.scaleRun
import org.powerkettle.analysis.sessionResult

/** Wall-clock time of one analysis stage, milliseconds. */
data class StageTiming(val stage: String, val ms: Double)

/** Timing harness for the speed check (JVM test and the `:bench` phone app). */
object Benchmark {
    /**
     * Repeats [run]'s samples, with consecutive sample indices (no gaps), until [minutes] of
     * samples at its `rateHz` (`ceil(60 * minutes * rateHz)` rows). Statuses and packet times are
     * dropped; rows stay in primitive arrays.
     */
    fun tile(run: Run, minutes: Double): Run {
        require(run.n > 0) { "cannot tile an empty run" }
        val total = ceil(minutes * 60.0 * run.rateHz).toInt()
        val raw = ShortArray(total * 6)
        val src = run.raw
        var pos = 0
        while (pos < raw.size) {
            val len = minOf(src.size, raw.size - pos)
            System.arraycopy(src, 0, raw, pos, len)
            pos += len
        }
        val first = run.sampleIndex[0]
        val index = LongArray(total) { first + it }
        return Run(
            sampleIndex = index, raw = raw, gaps = emptyList(), statuses = emptyList(),
            rateHz = run.rateHz, accRangeG = run.accRangeG, gyroRangeDps = run.gyroRangeDps,
            rateEstimated = run.rateEstimated,
        )
    }

    /**
     * Times the stages of `analyseRun` on [run] (scaleRun, calibrateRun, motionStages, then
     * buildSets with labels, paths and metrics), then their total.
     */
    fun batch(run: Run, bell: BellProfile = BellProfile(), cfg: AnalysisConfig = AnalysisConfig()): List<StageTiming> =
        batchWithResult(run, bell, cfg).first

    /** [batch] and the analysis result it timed. */
    internal fun batchWithResult(run: Run, bell: BellProfile, cfg: AnalysisConfig): Pair<List<StageTiming>, SessionResult> {
        val out = ArrayList<StageTiming>()
        val start = System.nanoTime()
        var t = start
        fun lap(stage: String) {
            val now = System.nanoTime()
            out.add(StageTiming(stage, (now - t) / 1e6))
            t = System.nanoTime()
        }
        val raw = scaleRun(run).also { lap("scaleRun") }
        val (calib, imu, warnings) = calibrateRun(raw, bell, cfg.calibration, null).also { lap("calibrateRun") }
        if (!run.rateEstimated) warnings.add(WARN_NOMINAL_RATE)
        val m = motionStages(imu, calib, bell, cfg).also { lap("motionStages") }
        val res = sessionResult(imu, calib, m, warnings, cfg, null).also { lap("buildSets+paths+metrics") }
        out.add(StageTiming("total", (System.nanoTime() - start) / 1e6))
        return out to res
    }

    fun report(timings: List<StageTiming>, extra: String = ""): String = buildString {
        if (extra.isNotEmpty()) appendLine(extra)
        val width = timings.maxOfOrNull { it.stage.length } ?: 0
        for (s in timings) appendLine("${s.stage.padEnd(width)}  ${"%.1f".format(java.util.Locale.ROOT, s.ms)} ms")
    }
}
