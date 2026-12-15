package org.powerkettle.analysis

import java.io.File
import kotlin.math.ceil
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag
import org.powerkettle.analysis.bench.Benchmark

class BenchmarkTest {
    private fun swings(): Run =
        toRecording(readRawLog(File(File(Oracle.dir, "swings"), "run.pkraw").readBytes())).runs[0]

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
    fun batchTimesThePipelineStagesInOrder() {
        val timings = Benchmark.batch(Benchmark.tile(swings(), 1.0))
        assertEquals(stages, timings.map { it.stage })
        assertTrue(timings.all { it.ms > 0.0 }, timings.toString())
        val report = Benchmark.report(timings, "extra line")
        for (s in stages) assertContains(report, s)
        assertContains(report, "extra line")
    }

    /**
     * 30 minutes on the JVM, in a 512 MB heap (Review Focus 5: an OutOfMemoryError fails the
     * test); run with `./gradlew :analysis:slowTest`. Every tile's 10 swings are found.
     */
    @Test
    @Tag("slow")
    fun thirtyMinuteBatch() {
        val source = swings()
        val run = Benchmark.tile(source, 30.0)
        val (timings, res) = Benchmark.batchWithResult(run, BellProfile(), AnalysisConfig())
        println(Benchmark.report(timings, "JVM, ${run.n} samples, max heap ${Runtime.getRuntime().maxMemory() / (1 shl 20)} MB"))
        assertEquals(stages, timings.map { it.stage })
        val tiles = run.n / source.n
        assertTrue(res.sets.sumOf { it.reps.size } >= 10 * tiles, "${res.sets.sumOf { it.reps.size }} reps in $tiles tiles")
    }
}
