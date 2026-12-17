package org.powerkettle.analysis

import java.io.File
import java.io.PrintWriter
import org.powerkettle.analysis.bench.Benchmark

/**
 * Result-identity dump for speed work (every analysis result must stay bit-identical): writes, to
 * one text file, every result of every oracle scenario and of the speed check's 30-minute tiles, so
 * that a change can be checked by comparing the file (or its md5) before and after.
 *
 * Usage: `IdentityDumpKt <oracle dir> <out file> [--no-tiles]`. Per scenario: [analyseSession] on
 * the recording (summary), then per run [analyseRun] (its summary and [dumpResult]: every rep
 * double, feature, flag, index and path value at full precision, the calibration), every live
 * event (JSON, the index of the packet's last sample) fed in 19-sample packets and `finish()`.
 * Tiles (the bench's clip `mixed_demo`, 30 minutes, plain and with an unbridged gap every 5
 * minutes): the batch, and the live feed and `finish()`. Errors are written as their class and
 * message. Doubles are written as their raw bits (hex), so NaN payloads and -0.0 count too.
 */
fun main(args: Array<String>) {
    require(args.size in 2..3) { "usage: IdentityDumpKt <oracle dir> <out file> [--no-tiles]" }
    val dir = File(args[0])
    val tiles = args.getOrNull(2) != "--no-tiles"
    PrintWriter(File(args[1]).bufferedWriter()).use { out ->
        for (sc in dir.listFiles { f -> f.isDirectory }!!.map { it.name }.sorted()) {
            val rec = toRecording(readRawLog(File(File(dir, sc), "run.pkraw").readBytes()))
            out.println("== $sc")
            out.println("session ${attempt { analyseSession(rec).summary().toString() }}")
            for ((k, run) in rec.runs.withIndex()) {
                if (run.n == 0) continue
                out.println("-- run $k")
                dumpRun(out, run)
            }
        }
        if (tiles) {
            val clip = toRecording(readRawLog(File(File(dir, "mixed_demo"), "run.pkraw").readBytes())).runs[0]
            out.println("== tile 30 min")
            dumpRun(out, Benchmark.tile(clip, 30.0))
            out.println("== tile 30 min, gaps")
            dumpRun(out, Benchmark.tileWithGaps(clip, 30.0, Benchmark.descentRow(clip)))
        }
    }
}

/** [block]'s value, or its exception's class and message. */
private fun attempt(block: () -> String): String = try {
    block()
} catch (e: Exception) {
    "error ${e.javaClass.name}: ${e.message}"
}

private fun bits(x: Double): String = java.lang.Long.toHexString(java.lang.Double.doubleToRawLongBits(x))

private fun bits(x: DoubleArray): String = x.joinToString(",") { bits(it) }

/** The batch of [run], then its live feed (19-sample packets) and `finish()`. */
private fun dumpRun(out: PrintWriter, run: Run) {
    out.println("batch ${attempt { dumpResult(analyseRun(run)) }}")
    val live = LiveAnalyser(BellProfile(), AnalysisConfig(), run.rateHz, run.accRangeG, run.gyroRangeDps, run.rateEstimated)
    val idx = run.sampleIndex
    var lo0 = 0
    val events = StringBuilder()
    val fed = attempt {
        while (lo0 < run.n) {
            var hi0 = lo0 + 1
            while (hi0 < run.n && idx[hi0] == idx[hi0 - 1] + 1) hi0++
            for (lo in lo0 until hi0 step Benchmark.PACKET_SAMPLES) {
                val hi = minOf(lo + Benchmark.PACKET_SAMPLES, hi0)
                for (e in live.feed(idx[lo], run.raw.copyOfRange(6 * lo, 6 * hi))) {
                    events.append("event ").append(idx[hi - 1]).append(' ').append(e.toJson()).append('\n')
                    if (e is RepEvent) events.append("path ").append(e.path.joinToString(";") { bits(it) }).append('\n')
                }
            }
            lo0 = hi0
        }
        "ok"
    }
    out.print(events)
    out.println("feed $fed")
    out.println("finish ${attempt { dumpResult(live.finish()) }}")
}

/** Every field of [res] at full precision (summary, calibration, sets, reps with features and paths). */
private fun dumpResult(res: SessionResult): String = buildString {
    appendLine(res.summary().toString())
    val c = res.calib
    appendLine(
        "calib ${bits(c.gyroBias)} ${bits(c.upS)} ${bits(c.outS)} ${bits(c.leverArmS)} ${bits(c.q0)} ${c.still} " +
            "${bits(c.gMeasured)} ${c.warnings}",
    )
    appendLine("duration ${bits(res.durationS)} warnings ${res.warnings} version ${res.algorithmVersion} t ${res.t.size}")
    appendLine("metrics ${res.metrics}")
    for ((k, s) in res.sets.withIndex()) {
        appendLine("set $k ${s.iStart} ${s.iEnd} ${bits(s.tStart)} ${bits(s.tEnd)} ${bits(s.restBeforeS)} ${res.setMetrics[k]}")
        for (r in s.reps) {
            appendLine(
                "rep ${r.iLow} ${r.iTop} ${r.iTopEnd} ${r.iEnd} ${r.kind} ${r.hand} ${bits(r.confidence)} " +
                    "${bits(r.powerW)} ${bits(r.peakPowerW)} ${bits(r.peakVelocityMs)} ${bits(r.workConJ)} ${bits(r.workEccJ)} " +
                    "${bits(r.apexM)} ${bits(r.conDurationS)} ${bits(r.cycleS)} ${r.flags}",
            )
            appendLine("features " + r.features.entries.joinToString(",") { "${it.key}=${bits(it.value)}" })
            val p = r.path
            appendLine("path " + (if (p == null) "null" else "${p.rows}x${p.cols} ${bits(p.data)}"))
        }
    }
}
