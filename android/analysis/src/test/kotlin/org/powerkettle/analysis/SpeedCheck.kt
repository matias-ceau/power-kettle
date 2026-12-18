package org.powerkettle.analysis

import java.io.File
import org.powerkettle.analysis.bench.Benchmark

/**
 * Speed check of the 30-minute cases on this JVM (Gradle task `speedCheck`): after one warm-up run
 * of each, the median of [runs] runs of the batch per stage ([Benchmark.batch]), the batch with an
 * unbridged gap every 5 minutes, and the live feed in 19-sample packets with `finish()`
 * ([Benchmark.live]), on the bench's clip tiled to 30 minutes; and the live feed of the clip with
 * a long hand-held hang after a pending low ([hangRun], 60 s and 5 minutes: the live window grows
 * while the low waits for its top), per-feed p99 / max (the 5-minute hang: one run, it takes ~1 min).
 *
 * Usage: `SpeedCheckKt <run.pkraw> [runs] [cases]`, [runs] 3 by default, [cases] a comma-separated
 * subset of `batch,gaps,live,hang` (all by default). The hang's hold comes from the oracle's
 * `live_long_hold`, next to the clip's scenario directory.
 */
fun main(args: Array<String>) {
    val clip = toRecording(readRawLog(File(args[0]).readBytes())).runs[0]
    val runs = args.getOrNull(1)?.toInt() ?: 3
    val cases = (args.getOrNull(2) ?: "batch,gaps,live,hang").split(',')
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
    if ("hang" in cases) {
        val hold = toRecording(readRawLog(File(File(args[0]).parentFile.parentFile, "live_long_hold/run.pkraw").readBytes())).runs[0]
        Benchmark.live(hangRun(clip, hold, 60.0)) // warm-up
        for (seconds in listOf(60, 300)) {
            val run = hangRun(clip, hold, seconds.toDouble())
            val all = List(if (seconds > 60) 1 else runs) { Benchmark.live(run) } // the long hang: one run
            println("hang $seconds s (${run.n} samples), median of ${all.size}, ms:")
            for ((name, f) in listOf<Pair<String, (org.powerkettle.analysis.bench.LiveTiming) -> Double>>(
                "p99" to { it.p99Ms }, "max" to { it.maxMs }, "total feed" to { it.totalMs },
            )) {
                val xs = all.map(f)
                println("  ${name.padEnd(24)} ${"%.2f".format(java.util.Locale.ROOT, median(xs)).padStart(8)}   " +
                    "(${xs.joinToString(" ") { "%.2f".format(java.util.Locale.ROOT, it) }})")
            }
        }
    }
}

/**
 * [clip] with [seconds] of a hand-held static hold inserted 0.1 s after the low of its first set's
 * third rep: rows cycled from the longest hand-held window of [hold] (less 0.5 s at each end). The
 * low stays pending (no top is confirmed during the hold), so the live window grows over the whole
 * hold, and the hold, a static run longer than restMinS reaching the window's end, has its tremor
 * RMS evaluated every tick.
 */
fun hangRun(clip: Run, hold: Run, seconds: Double): Run {
    val held = staticWindows(scaleRun(hold), AnchorConfig()).second.maxBy { it.last - it.first }
    val margin = Math.rint(0.5 * hold.rateHz).toInt()
    val at = analyseRun(clip).sets[0].reps[2].iLow + Math.rint(0.1 * clip.rateHz).toInt()
    val k = Math.rint(seconds * clip.rateHz).toInt()
    val raw = ShortArray(6 * (clip.n + k))
    System.arraycopy(clip.raw, 0, raw, 0, 6 * at)
    val span = held.last - held.first + 1 - 2 * margin
    for (i in 0 until k) System.arraycopy(hold.raw, 6 * (held.first + margin + i % span), raw, 6 * (at + i), 6)
    System.arraycopy(clip.raw, 6 * at, raw, 6 * (at + k), 6 * (clip.n - at))
    return Run(
        LongArray(clip.n + k) { clip.sampleIndex[0] + it }, raw, emptyList(), emptyList(), clip.rateHz, clip.accRangeG,
        clip.gyroRangeDps, clip.rateEstimated,
    )
}
