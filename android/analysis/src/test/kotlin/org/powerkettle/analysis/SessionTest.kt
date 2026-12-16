package org.powerkettle.analysis

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.JsonObject

class SessionTest {
    private val sc = "snatch_lr"

    /** Rows [a, b) of [run] as a run of its own: indices re-based to 0, statuses and packets re-based. */
    private fun slice(run: Run, a: Int, b: Int): Run {
        val statuses = run.statuses.filter { it.sampleIndex > a && it.sampleIndex <= b }.map { it.copy(sampleIndex = it.sampleIndex - a) }
        val span = if (statuses.isEmpty()) 0.0 else (statuses.last().timeUs - statuses.first().timeUs) / 1e6
        val estimated = statuses.size >= 2 && span >= MIN_RATE_SPAN_S
        return Run(
            LongArray(b - a) { run.sampleIndex[a + it] - a }, run.raw.copyOfRange(6 * a, 6 * b), emptyList(), statuses,
            if (estimated) estimateRate(statuses, run.rateHz) else run.rateHz, run.accRangeG, run.gyroRangeDps, estimated,
            run.packetTimes.filter { it[1] >= a && it[1] < b }.map { doubleArrayOf(it[0], it[1] - a) }.toTypedArray(),
        )
    }

    private fun recording(vararg runs: Run) = Recording(runs.toList(), emptyList(), emptyList(), JsonObject(emptyMap()))

    private val whole = scenarioRun(sc)
    private val sets = truthSets(sc)

    /** Run B starts at row [cut]; run A is everything before. */
    private fun split(cut: Int, endB: Int = whole.n) = slice(whole, 0, cut) to slice(whole, cut, endB)

    /** The hold after the R set is the only still window of its second half: stop before it. */
    private val noStillEnd = truthReps(sc).last().iLow + 578

    private fun midRest() = (sets[0].second + sets[1].first) / 2
    private fun midSet() = (sets[1].first + sets[1].second) / 2

    private fun reps(a: SessionAnalysis) = a.sets.flatMap { it.set.reps }

    @Test fun twoRunsSplitInTheRestGiveTwoNumberedSets() {
        val (a, b) = split(midRest())
        val s = analyseSession(recording(a, b))
        val ra = analyseRun(a)
        val rb = analyseRun(b, priorCalib = ra.calib)
        assertEquals(listOf(null, null), s.runs.map { it.error })
        assertEquals(listOf(1, 2), s.sets.map { it.number })
        assertEquals(listOf(0, 1), s.sets.map { it.run })
        assertEquals(ra.sets.size + rb.sets.size, s.sets.size)
        val nReps = ra.sets.sumOf { it.reps.size } + rb.sets.sumOf { it.reps.size }
        assertEquals(nReps, reps(s).size)
        assertEquals(ra.metrics.workJ + rb.metrics.workJ, s.metrics.workJ, 1e-9)
        assertEquals(ra.durationS + rb.durationS, s.durationS, 1e-12)
        val expected = sessionMetrics(s.sets.map { it.set }, s.durationS)
        assertEquals(expected, s.metrics)
        val direct = sessionMetrics(ra.sets + rb.sets, ra.durationS + rb.durationS)
        assertEquals(direct.bestEfforts, s.metrics.bestEfforts)
        assertEquals(direct.repsByKindHand, s.metrics.repsByKindHand)
        assertTrue(s.metrics.bestEfforts.isNotEmpty())
        assertEquals(nReps, s.metrics.repsByKindHand.values.sum())
    }

    @Test fun runBStartingMidSetCarriesTheCalibration() {
        // B is the middle of the R set to just before the hold after it: no still window
        val (a, b) = split(midSet(), endB = noStillEnd)
        val s = analyseSession(recording(a, b))
        assertEquals(listOf(null, null), s.runs.map { it.error })
        val rb = assertNotNull(s.runs[1].result)
        assertTrue(WARN_CARRIED_CALIBRATION in rb.warnings, "${rb.warnings}")
        assertTrue(WARN_CARRIED_CALIBRATION !in assertNotNull(s.runs[0].result).warnings)
        assertTrue(s.warnings.any { it == "run 1: $WARN_CARRIED_CALIBRATION" })
        // run A holds the L set and the first half of the R set, run B the second half
        assertEquals(listOf(1, 2, 3), s.sets.map { it.number })
        assertEquals(listOf(0, 0, 1), s.sets.map { it.run })
        assertTrue(rb.sets.sumOf { it.reps.size } > 0)
    }

    @Test fun aFirstRunWithoutAStillWindowHasAnErrorAndLaterRunsAreAnalysed() {
        val (_, b) = split(midSet(), endB = noStillEnd) // no still window, no prior
        val (_, c) = split(midRest())
        val s = analyseSession(recording(b, c))
        assertEquals(listOf(0, 1), s.runs.map { it.index })
        assertNull(s.runs[0].result)
        assertTrue(!s.runs[0].error.isNullOrEmpty())
        assertNotNull(s.runs[1].result)
        assertEquals(listOf(1), s.sets.map { it.number })
        assertEquals(listOf(1), s.sets.map { it.run })
        assertEquals(analyseRun(c).durationS, s.durationS, 1e-12)
        assertTrue(s.warnings.any { it.startsWith("run 0: not analysed") })
        val js = s.summary()["runs"]!!.jsonArray
        assertEquals(s.runs[0].error, js[0].jsonObject["error"]!!.jsonPrimitive.content)
    }

    @Test fun aSingleRunMatchesAnalyseRun() {
        val r = analyseRun(whole)
        val s = analyseSession(recording(whole))
        assertEquals(r.metrics, s.metrics)
        assertEquals(r.durationS, s.durationS, 0.0)
        assertEquals(r.sets.size, s.sets.size)
        assertEquals(r.sets.flatMap { it.reps }.map { it.iLow to it.powerW }, reps(s).map { it.iLow to it.powerW })
        assertEquals(r.setMetrics, s.sets.map { it.metrics })
    }

    @Test fun emptyRunsAreSkipped() {
        val empty = slice(whole, 0, 0)
        val s = analyseSession(recording(empty, whole, empty))
        assertEquals(listOf(1), s.runs.map { it.index })
        assertEquals(analyseRun(whole).metrics, s.metrics)
        assertEquals(0, analyseSession(recording()).sets.size)
    }

    @Test fun summaryNumbersSetsAndRepsAcrossRuns() {
        val (a, b) = split(midRest())
        val s = analyseSession(recording(a, b))
        val js = s.summary()
        assertEquals(ALGORITHM_VERSION, js["algorithm_version"]!!.jsonPrimitive.content)
        assertEquals(listOf(1, 2), js["sets"]!!.jsonArray.map { it.jsonObject["number"]!!.jsonPrimitive.int })
        assertEquals(listOf(0, 1), js["sets"]!!.jsonArray.map { it.jsonObject["run"]!!.jsonPrimitive.int })
        val reps = js["reps"]!!.jsonArray
        assertEquals(reps(s).size, reps.size)
        assertEquals(reps.indices.toList(), reps.map { it.jsonObject["index"]!!.jsonPrimitive.int })
        assertEquals(reps(s).size, reps.size)
        val first = analyseRun(a).sets.sumOf { it.reps.size }
        assertEquals(List(reps.size) { if (it < first) 1 else 2 }, reps.map { it.jsonObject["set"]!!.jsonPrimitive.int })
        assertEquals(List(reps.size) { if (it < first) 0 else 1 }, reps.map { it.jsonObject["run"]!!.jsonPrimitive.int })
        assertEquals(2, (js["runs"] as JsonArray).size)
        assertTrue("calibration" in js["runs"]!!.jsonArray[0].jsonObject)
        assertTrue("metrics" in js)
        // each run's start on the phone clock: the phone time of its first packet
        assertEquals(
            listOf(a.packetTimes[0][0], b.packetTimes[0][0]),
            js["runs"]!!.jsonArray.map { it.jsonObject["start_phone_ms"]!!.jsonPrimitive.double },
        )
        assertTrue(b.packetTimes[0][0] > a.packetTimes[0][0])
        // a run without packet times: null
        val bare = Run(a.sampleIndex, a.raw, a.gaps, a.statuses, a.rateHz, a.accRangeG, a.gyroRangeDps, a.rateEstimated)
        assertEquals(JsonNull, analyseSession(recording(bare)).summary()["runs"]!!.jsonArray[0].jsonObject["start_phone_ms"])
    }

    @Test fun aLabelWithPhoneMsReachesOnlyItsRun() {
        val (a, b) = split(midRest())
        // the same sample index in both runs; phoneMs picks run B (its packets start later)
        val startB = b.packetTimes[0][0]
        val lowB = analyseRun(b, priorCalib = analyseRun(a).calib).sets[0].reps[0].iLow.toLong()
        val lab = mapOf(lowB to RepLabel(kind = "other", phoneMs = startB + 100.0))
        val s = analyseSession(recording(a, b), labels = lab)
        val flagged = s.sets.map { st -> st.set.reps.count { "relabelled" in it.flags } }
        assertEquals(listOf(0, 1), flagged)
        assertEquals("other", s.sets[1].set.reps[0].kind)
        // without phoneMs the label applies to every run's rep at that index
        val s2 = analyseSession(recording(a, b), labels = mapOf(lowB to RepLabel(kind = "other")))
        assertTrue(s2.sets[1].set.reps.any { "relabelled" in it.flags })
    }
}
