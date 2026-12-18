package org.powerkettle.analysis.bench

import kotlin.math.ceil
import org.powerkettle.analysis.AnalysisConfig
import org.powerkettle.analysis.BellProfile
import org.powerkettle.analysis.LiveAnalyser
import org.powerkettle.analysis.Run
import org.powerkettle.analysis.SessionResult
import org.powerkettle.analysis.analyseRun
import org.powerkettle.analysis.analyseRunTimed

/** Wall-clock time of one analysis stage, milliseconds. */
data class StageTiming(val stage: String, val ms: Double)

/**
 * Wall-clock time of the live analyser, milliseconds: its `feed` calls (percentiles per feed,
 * nearest rank, and their sum), then its `finish()` (the end-of-session batch on everything fed;
 * the analyser releases its scaled buffers first and keeps only the raw rows).
 */
data class LiveTiming(
    val feeds: Int, val p50Ms: Double, val p99Ms: Double, val maxMs: Double, val totalMs: Double, val finishMs: Double,
)

/**
 * Peak heap in use while it runs: a daemon thread reads `totalMemory - freeMemory` every
 * [periodMs] ms (and [sample] can be called at stage boundaries) until [stop]. The figure counts
 * garbage not yet collected, so it is an upper bound of what the work needs at most; whether the
 * work fits a heap is shown by running it under that heap.
 */
class HeapSampler(private val periodMs: Long = 10) {
    @Volatile private var running = true
    @Volatile private var peak = 0L
    private val thread = Thread({
        while (running) {
            sample()
            try {
                Thread.sleep(periodMs)
            } catch (e: InterruptedException) {
                break
            }
        }
    }, "heap-sampler").apply {
        isDaemon = true
        start()
    }

    /** Reads the heap in use now. */
    @Synchronized
    fun sample() {
        val rt = Runtime.getRuntime()
        val used = rt.totalMemory() - rt.freeMemory()
        if (used > peak) peak = used
    }

    /** Stops the thread; returns the peak heap in use seen, in bytes. */
    fun stop(): Long {
        running = false
        thread.interrupt()
        thread.join()
        sample()
        return peak
    }
}

/** Timing harness for the speed check (JVM test and the `:bench` phone app). */
object Benchmark {
    /** Samples per BLE packet fed by [live]. */
    const val PACKET_SAMPLES = 19

    /**
     * Repeats [run]'s samples, with consecutive sample indices (no gaps), until [minutes] of
     * samples at its `rateHz` (`ceil(60 * minutes * rateHz)` rows). Statuses and packet times are
     * dropped; rows stay in primitive arrays.
     */
    fun tile(run: Run, minutes: Double): Run {
        require(run.n > 0) { "cannot tile an empty run" }
        require(minutes > 0.0) { "minutes must be positive, got $minutes" }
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
     * [tile] with an unbridged gap of [gapS] (rows removed, their sample indices skipped, as lost
     * packets) every [everyMinutes]: in the tile holding each mark, centred on the tile's row
     * [gapAtRow] (a row of [run]; [descentRow] places it mid-descent, so the run still analyses and
     * the tilt correction after the gap is exercised).
     */
    fun tileWithGaps(run: Run, minutes: Double, gapAtRow: Int, everyMinutes: Double = 5.0, gapS: Double = 0.4): Run {
        require(everyMinutes > 0.0) { "everyMinutes must be positive, got $everyMinutes" }
        val base = tile(run, minutes)
        val g = Math.rint(gapS * run.rateHz).toInt()
        require(g > 0 && gapAtRow - g / 2 > 0 && gapAtRow - g / 2 + g < run.n) { "gap at row $gapAtRow does not fit in the run" }
        val every = everyMinutes * 60.0 * run.rateHz
        val starts = ArrayList<Int>() // first removed row of each gap
        var mark = 1
        while (true) {
            val tileStart = (mark * every).toLong() / run.n * run.n
            val lo = tileStart + gapAtRow - g / 2
            if (lo + g >= base.n) break
            if (starts.isEmpty() || lo > starts.last()) starts.add(lo.toInt()) // one gap per tile
            mark++
        }
        val keep = base.n - g * starts.size
        val raw = ShortArray(6 * keep)
        val index = LongArray(keep)
        val gaps = ArrayList<Pair<Long, Long>>()
        var k = 0
        var from = 0
        for (lo in starts + base.n) {
            val len = lo - from
            System.arraycopy(base.raw, 6 * from, raw, 6 * k, 6 * len)
            System.arraycopy(base.sampleIndex, from, index, k, len)
            k += len
            if (lo < base.n) gaps.add(base.sampleIndex[lo - 1] to base.sampleIndex[lo + g])
            from = lo + g
        }
        return Run(
            sampleIndex = index, raw = raw, gaps = gaps, statuses = emptyList(), rateHz = run.rateHz,
            accRangeG = run.accRangeG, gyroRangeDps = run.gyroRangeDps, rateEstimated = run.rateEstimated,
        )
    }

    /** The row of [run] in the middle of the descent (top end to next low) of the middle rep of its first set. */
    fun descentRow(run: Run, bell: BellProfile = BellProfile(), cfg: AnalysisConfig = AnalysisConfig()): Int {
        val reps = analyseRun(run, bell, cfg).sets.firstOrNull()?.reps
        require(!reps.isNullOrEmpty()) { "the run holds no rep" }
        val r = reps[reps.size / 2]
        return (r.iTopEnd + r.iEnd) / 2
    }

    /**
     * Times the stages of `analyseRun` on [run] (scaleRun, calibrateRun, motionStages, then
     * buildSets with labels, paths and metrics; the pipeline's own `analyseRunTimed`), then their
     * total.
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
        val res = analyseRunTimed(run, bell, cfg, null, null, ::lap)
        out.add(StageTiming("total", (System.nanoTime() - start) / 1e6))
        return out to res
    }

    /**
     * Feeds [run] to a [LiveAnalyser] in packets of PACKET_SAMPLES consecutive samples (split at
     * gaps, as `test_live.feed_all`), timing each `feed` call, then times its `finish()`.
     */
    fun live(run: Run, bell: BellProfile = BellProfile(), cfg: AnalysisConfig = AnalysisConfig()): LiveTiming =
        liveWithResult(run, bell, cfg).first

    /** [live] and the result of `finish()`. */
    internal fun liveWithResult(run: Run, bell: BellProfile, cfg: AnalysisConfig): Pair<LiveTiming, SessionResult> {
        require(run.n > 0) { "cannot feed an empty run" }
        val analyser = LiveAnalyser(bell, cfg, run.rateHz, run.accRangeG, run.gyroRangeDps, run.rateEstimated)
        val idx = run.sampleIndex
        var times = LongArray(run.n / PACKET_SAMPLES + 16) // ns per feed (primitive: alive during finish)
        var feeds = 0
        var lo0 = 0
        while (lo0 < run.n) {
            var hi0 = lo0 + 1
            while (hi0 < run.n && idx[hi0] == idx[hi0 - 1] + 1) hi0++
            for (lo in lo0 until hi0 step PACKET_SAMPLES) {
                val packet = run.raw.copyOfRange(6 * lo, 6 * minOf(lo + PACKET_SAMPLES, hi0))
                val t0 = System.nanoTime()
                analyser.feed(idx[lo], packet)
                val dt = System.nanoTime() - t0
                if (feeds == times.size) times = times.copyOf(2 * feeds)
                times[feeds++] = dt
            }
            lo0 = hi0
        }
        val t0 = System.nanoTime()
        val res = analyser.finish()
        val finishMs = (System.nanoTime() - t0) / 1e6
        val sorted = times.copyOf(feeds).also { it.sort() }
        fun rank(q: Double) = sorted[maxOf(0, ceil(q * feeds).toInt() - 1)] / 1e6
        return LiveTiming(feeds, rank(0.50), rank(0.99), sorted[feeds - 1] / 1e6, sorted.sum() / 1e6, finishMs) to res
    }

    fun report(timings: List<StageTiming>, extra: String = ""): String = buildString {
        if (extra.isNotEmpty()) appendLine(extra)
        val width = timings.maxOfOrNull { it.stage.length } ?: 0
        for (s in timings) appendLine("${s.stage.padEnd(width)}  ${ms(s.ms)} ms")
    }

    fun report(live: LiveTiming, extra: String = ""): String = buildString {
        if (extra.isNotEmpty()) appendLine(extra)
        appendLine("feeds  ${live.feeds} (${PACKET_SAMPLES} samples each)")
        appendLine("p50    ${ms(live.p50Ms, 2)} ms")
        appendLine("p99    ${ms(live.p99Ms, 2)} ms")
        appendLine("max    ${ms(live.maxMs, 2)} ms")
        appendLine("total  ${ms(live.totalMs)} ms")
        appendLine("finish ${ms(live.finishMs)} ms (batch on everything fed)")
    }

    private fun ms(v: Double, digits: Int = 1) = "%.${digits}f".format(java.util.Locale.ROOT, v)
}
