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

    private val stages = listOf("scaleRun", "calibrate", "correctAccScale", "estimateOrientation", "total")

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
    fun batchTimesTheFiveStagesInOrder() {
        val timings = Benchmark.batch(Benchmark.tile(swings(), 1.0))
        assertEquals(stages, timings.map { it.stage })
        assertTrue(timings.all { it.ms > 0.0 }, timings.toString())
        val report = Benchmark.report(timings, "extra line")
        for (s in stages) assertContains(report, s)
        assertContains(report, "extra line")
    }

    /** 30 minutes on the JVM; run with `./gradlew :analysis:slowTest`. */
    @Test
    @Tag("slow")
    fun thirtyMinuteBatch() {
        val run = Benchmark.tile(swings(), 30.0)
        val timings = Benchmark.batch(run)
        println(Benchmark.report(timings, "JVM, ${run.n} samples"))
        assertEquals(stages, timings.map { it.stage })
    }
}
