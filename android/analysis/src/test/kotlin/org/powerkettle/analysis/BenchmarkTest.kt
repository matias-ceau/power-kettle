package org.powerkettle.analysis

import java.io.File
import kotlin.math.ceil
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag
import org.powerkettle.analysis.bench.Benchmark
import org.powerkettle.analysis.bench.HeapSampler
import org.powerkettle.analysis.bench.StageTiming

class BenchmarkTest {
    private fun swings(): Run =
        toRecording(readRawLog(File(File(Oracle.dir, "swings"), "run.pkraw").readBytes())).runs[0]

    /**
     * Wall-clock limits of the 30-minute cases (ms), cold JVM in the slow tests' heap: about four
     * times this machine's figures (2026-12-17, after the speed work: batch 0.9 s, gaps 1.4 s,
     * live p99 0.8 ms, finish 0.4 s), a margin for slower CI runners; the spec's own targets (a
     * phone 1.5-2x slower) are a batch under ~10 s and a live update well under 100 ms.
     */
    private val maxBatchMs = 4_000.0
    private val maxGapsMs = 6_000.0
    private val maxLiveP99Ms = 10.0
    private val maxFinishMs = 4_000.0

    /** The "total" timing of [timings]. */
    private fun total(timings: List<StageTiming>): Double = timings.single { it.stage == "total" }.ms

    /** Stops [sampler]; the max heap and the peak heap used, for the timing report. */
    private fun heap(sampler: HeapSampler): String =
        "max heap ${Runtime.getRuntime().maxMemory() / (1 shl 20)} MB, peak used ${sampler.stop() / (1 shl 20)} MB"

    private val stages = listOf("scaleRun", "calibrateRun", "motionStages", "buildSets+paths+metrics", "total")

    @Test
    fun tileGivesConsecutiveIndicesForTheRequestedDuration() {
        val run = swings()
        val tiled = Benchmark.tile(run, 1.0)
        assertEquals(ceil(60 * run.rateHz).toInt(), tiled.n)
        assertEquals(tiled.n * 6, tiled.raw.size)
        for (i in 1 until tiled.n) assertEquals(tiled.sampleIndex[i - 1] + 1, tiled.sampleIndex[i], "index $i")
        assertTrue(tiled.gaps.isEmpty())
        assertEquals(run.rateHz, tiled.rateHz)
        assertEquals(run.accRangeG, tiled.accRangeG)
        // The samples repeat: the row after the source's last row is the source's first row.
        for (j in 0 until 6) assertEquals(run.raw[j], tiled.raw[run.n * 6 + j])
    }

    @Test
    fun tileRejectsANonPositiveDuration() {
        assertFailsWith<IllegalArgumentException> { Benchmark.tile(swings(), 0.0) }
        assertFailsWith<IllegalArgumentException> { Benchmark.tile(swings(), -1.0) }
    }

    /** A 0.4 s gap every 5 minutes, at the given row of the tile holding each mark. */
    @Test
    fun tileWithGapsCutsAGapEveryInterval() {
        val run = swings()
        val at = Benchmark.descentRow(run)
        val plain = Benchmark.tile(run, 11.0)
        val gapped = Benchmark.tileWithGaps(run, 11.0, at)
        val g = Math.rint(0.4 * run.rateHz).toInt()
        assertEquals(2, gapped.gaps.size)
        assertEquals(plain.n - 2 * g, gapped.n)
        for ((m, gap) in gapped.gaps.withIndex()) {
            val lo = (5.0 * (m + 1) * 60 * run.rateHz).toLong() / run.n * run.n + at - g / 2
            assertEquals(plain.sampleIndex[0] + lo - 1 to plain.sampleIndex[0] + lo + g, gap)
        }
        var jumps = 0
        for (i in 1 until gapped.n) {
            val d = gapped.sampleIndex[i] - gapped.sampleIndex[i - 1]
            if (d != 1L) { assertEquals(g + 1L, d); jumps++ }
            // each kept row holds the samples of its index
            val src = (gapped.sampleIndex[i] - plain.sampleIndex[0]).toInt()
            for (j in 0 until 6) assertEquals(plain.raw[6 * src + j], gapped.raw[6 * i + j])
        }
        assertEquals(2, jumps)
    }

    /** The descent row lies between a rep's top and the next low. */
    @Test
    fun descentRowIsInADescent() {
        val run = swings()
        val reps = analyseRun(run).sets[0].reps
        val at = Benchmark.descentRow(run)
        assertTrue(reps.any { at > it.iTopEnd && at < it.iEnd }, "row $at")
    }

    /** `live` feeds every 19-sample packet and times each. */
    @Test
    fun liveTimesEveryPacket() {
        val run = swings()
        val t = Benchmark.live(run)
        assertEquals(ceil(run.n / 19.0).toInt(), t.feeds)
        assertTrue(t.p50Ms > 0.0 && t.p50Ms <= t.p99Ms && t.p99Ms <= t.maxMs && t.maxMs <= t.totalMs, t.toString())
        assertTrue(t.finishMs > 0.0, t.toString())
        val report = Benchmark.report(t, "extra line")
        for (s in listOf("feeds", "p50", "p99", "max", "total", "finish", "extra line")) assertContains(report, s)
    }

    /** The sampler sees an allocation made while it runs, and stops. */
    @Test
    fun heapSamplerSeesAnAllocation() {
        val sampler = HeapSampler(periodMs = 1)
        val before = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
        val block = LongArray(4 shl 20) // 32 MB
        sampler.sample()
        val peak = sampler.stop()
        assertTrue(peak >= block.size * 8L, "peak $peak, before $before")
    }

    @Test
    fun batchTimesThePipelineStagesInOrder() {
        val timings = Benchmark.batch(Benchmark.tile(swings(), 1.0))
        assertEquals(stages, timings.map { it.stage })
        assertTrue(timings.all { it.ms > 0.0 }, timings.toString())
        val report = Benchmark.report(timings, "extra line")
        for (s in stages) assertContains(report, s)
        assertContains(report, "extra line")
    }

    /**
     * 30 minutes on the JVM, in the slow tests' 256 MB heap (Review Focus 5: an OutOfMemoryError
     * fails the test); run with `./gradlew :analysis:slowTest`. Every tile's 10 swings are found,
     * in less than [maxBatchMs].
     */
    @Test
    @Tag("slow")
    fun thirtyMinuteBatch() {
        val source = swings()
        val run = Benchmark.tile(source, 30.0)
        val sampler = HeapSampler()
        val (timings, res) = Benchmark.batchWithResult(run, BellProfile(), AnalysisConfig())
        println(Benchmark.report(timings, "JVM, ${run.n} samples, ${heap(sampler)}"))
        assertEquals(stages, timings.map { it.stage })
        val tiles = run.n / source.n
        assertTrue(res.sets.sumOf { it.reps.size } >= 10 * tiles, "${res.sets.sumOf { it.reps.size }} reps in $tiles tiles")
        assertTrue(total(timings) < maxBatchMs, timings.toString())
    }

    /**
     * The 30-minute tile with a 0.4 s unbridged gap every 5 minutes, mid-descent: the tilt
     * correction after each gap (its iterations on the orientation alone, every region being closed
     * by a static window), timed (less than [maxGapsMs]) and in the slow tests' heap.
     */
    @Test
    @Tag("slow")
    fun thirtyMinuteBatchWithGaps() {
        val source = swings()
        val run = Benchmark.tileWithGaps(source, 30.0, Benchmark.descentRow(source))
        val sampler = HeapSampler()
        val (timings, res) = Benchmark.batchWithResult(run, BellProfile(), AnalysisConfig())
        println(Benchmark.report(timings, "JVM, ${run.n} samples, ${run.gaps.size} gaps, ${heap(sampler)}"))
        assertEquals(stages, timings.map { it.stage })
        assertEquals(6, run.gaps.size) // at 5, 10, ..., 30 min (the tile holding the 30-minute mark starts before it)
        val tiles = run.n / source.n
        assertTrue(res.sets.sumOf { it.reps.size } >= 10 * tiles - run.gaps.size, "${res.sets.sumOf { it.reps.size }} reps in $tiles tiles")
        assertTrue(total(timings) < maxGapsMs, timings.toString())
    }

    /**
     * The 30-minute tile fed live in 19-sample packets (per-feed p50 / p99 / max), then `finish()`
     * (the analyser's raw rows still alive), in the slow tests' heap: the app's end-of-session peak;
     * p99 below [maxLiveP99Ms], finish() below [maxFinishMs].
     */
    @Test
    @Tag("slow")
    fun thirtyMinuteLive() {
        val source = swings()
        val run = Benchmark.tile(source, 30.0)
        val sampler = HeapSampler()
        val (t, res) = Benchmark.liveWithResult(run, BellProfile(), AnalysisConfig())
        println(Benchmark.report(t, "JVM live, ${run.n} samples, ${heap(sampler)}"))
        assertEquals(ceil(run.n / 19.0).toInt(), t.feeds)
        val tiles = run.n / source.n
        assertTrue(res.sets.sumOf { it.reps.size } >= 10 * tiles, "${res.sets.sumOf { it.reps.size }} reps in $tiles tiles")
        assertTrue(t.p99Ms < maxLiveP99Ms, t.toString())
        assertTrue(t.finishMs < maxFinishMs, t.toString())
    }
}
