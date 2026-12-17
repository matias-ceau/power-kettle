package org.powerkettle.analysis

import java.io.File
import org.powerkettle.analysis.bench.Benchmark

/**
 * Speed check of the 30-minute cases on this JVM (Gradle task `speedCheck`): after one warm-up run
 * of each, the median of [runs] runs of the batch per stage ([Benchmark.batch]), the batch with an
 * unbridged gap every 5 minutes, and the live feed in 19-sample packets with `finish()`
 * ([Benchmark.live]), on the bench's clip tiled to 30 minutes.
 *
 * Usage: `SpeedCheckKt <run.pkraw> [runs] [cases]`, [runs] 3 by default, [cases] a comma-separated
 * subset of `batch,gaps,live` (all by default).
 */
fun main(args: Array<String>) {
    val clip = toRecording(readRawLog(File(args[0]).readBytes())).runs[0]
    val runs = args.getOrNull(1)?.toInt() ?: 3
    val cases = (args.getOrNull(2) ?: "batch,gaps,live").split(',')
    val plain = Benchmark.tile(clip, 30.0)
    val gapped = Benchmark.tileWithGaps(clip, 30.0, Benchmark.descentRow(clip))
    fun median(xs: List<Double>) = xs.sorted()[xs.size / 2]
    fun fmt(x: Double) = "%.1f".format(java.util.Locale.ROOT, x)
    fun batch(name: String, run: Run) {
        Benchmark.batch(run) // warm-up
        val all = List(runs) { Benchmark.batch(run) }
        println("$name (${run.n} samples, ${run.gaps.size} gaps), median of $runs, ms:")
        for (stage in all[0].map { it.stage }) {
            val xs = all.map { r -> r.first { it.stage == stage }.ms }
            println("  ${stage.padEnd(24)} ${fmt(median(xs)).padStart(8)}   (${xs.joinToString(" ") { fmt(it) }})")
        }
    }
    if ("batch" in cases) batch("batch", plain)
    if ("gaps" in cases) batch("gaps", gapped)
    if ("live" in cases) {
        Benchmark.live(plain) // warm-up
        val all = List(runs) { Benchmark.live(plain) }
        println("live (${plain.n} samples), median of $runs, ms:")
        val fields = listOf<Pair<String, (org.powerkettle.analysis.bench.LiveTiming) -> Double>>(
            "p50" to { it.p50Ms }, "p99" to { it.p99Ms }, "max" to { it.maxMs }, "total feed" to { it.totalMs },
            "finish" to { it.finishMs },
        )
        for ((name, f) in fields) {
            val xs = all.map(f)
            println("  ${name.padEnd(24)} ${"%.2f".format(java.util.Locale.ROOT, median(xs)).padStart(8)}   " +
                "(${xs.joinToString(" ") { "%.2f".format(java.util.Locale.ROOT, it) }})")
        }
    }
}
