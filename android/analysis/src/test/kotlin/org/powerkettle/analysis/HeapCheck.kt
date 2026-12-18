package org.powerkettle.analysis

import java.io.File
import org.powerkettle.analysis.bench.Benchmark

/**
 * Memory regression guard (Gradle task `heapCheck`): runs one 30-minute case of the speed check
 * in this JVM and prints its result. Run under a heap limit (`-Xmx`), it fails with an
 * OutOfMemoryError when the case no longer fits.
 *
 * Usage: `HeapCheckKt <run.pkraw> <case> [minutes]`, the clip being the oracle's `mixed_demo` run
 * (the bench app's clip), [minutes] 30 by default. Cases:
 * - `batch`: [analyseRun] on the clip tiled to [minutes] ([Benchmark.tile]);
 * - `gaps`: the same with an unbridged gap every 5 minutes ([Benchmark.tileWithGaps]);
 * - `live`: the tile fed to a [LiveAnalyser] in 19-sample packets, then `finish()`
 *   ([Benchmark.liveWithResult], the bench's live run);
 * - `laps`: `batch`, printing the heap retained after each stage of [analyseRunTimed], and
 *   `live-laps`: the live feed, printing the heap retained every quarter of it; both measure
 *   (after forced GCs), they guard nothing.
 */
fun main(args: Array<String>) {
    require(args.size in 2..3) { "usage: HeapCheckKt <run.pkraw> <batch|gaps|live|laps|live-laps> [minutes]" }
    val clip = toRecording(readRawLog(File(args[0]).readBytes())).runs[0]
    val minutes = args.getOrNull(2)?.toDouble() ?: 30.0
    val t0 = System.nanoTime()
    val res = when (args[1]) {
        "batch" -> analyseRun(Benchmark.tile(clip, minutes))
        "gaps" -> analyseRun(Benchmark.tileWithGaps(clip, minutes, Benchmark.descentRow(clip)))
        "live" -> Benchmark.liveWithResult(Benchmark.tile(clip, minutes), BellProfile(), AnalysisConfig()).second
        "laps" -> {
            val run = Benchmark.tile(clip, minutes)
            println("retained after tile: ${retainedMb()} MB")
            analyseRunTimed(run, BellProfile(), AnalysisConfig(), null, null) { println("retained after $it: ${retainedMb()} MB") }
        }
        "live-laps" -> liveLaps(Benchmark.tile(clip, minutes))
        else -> throw IllegalArgumentException("unknown case ${args[1]}")
    }
    println("retained with the result: ${retainedMb()} MB")
    println(
        "${args[1]}: ${res.sets.sumOf { it.reps.size }} reps, summary hash ${res.summary().toString().hashCode()}, " +
            "${(System.nanoTime() - t0) / 1_000_000} ms, max heap ${Runtime.getRuntime().maxMemory() shr 20} MB",
    )
}

/** Heap in use after forced GCs, MB (what is retained, up to the collector's accuracy). */
private fun retainedMb(): Long {
    val rt = Runtime.getRuntime()
    repeat(3) {
        System.gc()
        Thread.sleep(30)
    }
    return (rt.totalMemory() - rt.freeMemory()) shr 20
}

/** [run] fed live in 19-sample packets (no gaps), the heap retained every quarter of the feed, then `finish()`. */
private fun liveLaps(run: Run): SessionResult {
    println("retained after tile: ${retainedMb()} MB")
    val live = LiveAnalyser(BellProfile(), AnalysisConfig(), run.rateHz, run.accRangeG, run.gyroRangeDps, run.rateEstimated)
    var quarter = 1
    for (lo in 0 until run.n step Benchmark.PACKET_SAMPLES) {
        val hi = minOf(lo + Benchmark.PACKET_SAMPLES, run.n)
        live.feed(run.sampleIndex[lo], run.raw.copyOfRange(6 * lo, 6 * hi))
        if (hi >= quarter * run.n / 4) println("retained at ${25 * quarter++} % of the feed: ${retainedMb()} MB")
    }
    return live.finish()
}
