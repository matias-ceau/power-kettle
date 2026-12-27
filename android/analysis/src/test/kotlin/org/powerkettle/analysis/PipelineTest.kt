package org.powerkettle.analysis

import kotlin.math.abs
import kotlin.math.max
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * Port of `tests/test_pipeline.py`. Each simulator session is an oracle scenario with the same
 * moves and configuration (its truth in the fixtures): `pipeline_main` is the module's SESSION,
 * `swing_snatch` its GAP_SESSION (= SCALE_SESSION), `acc_scale_*` the accelerometer scale errors,
 * `parked_yaw_*` the parked-turned bell, `calibration_after_set` / `short_swings` /
 * `calibration_late` / `no_still_seed3` the calibration sessions, `reconnect` /
 * `reconnect_short_rest` the reconnect sessions, `lockout_*` the short lockouts. Gaps, crops and
 * sample edits are made here on the recorded run ([withGap], [crop], as the Python helpers). The CLI tests (`test_cli_*`) are
 * ported with the command line (`:cli`).
 */
class PipelineTest {
    companion object {
        const val SAT_REP = 5
        const val GAP_LEN = 40
        private val sim: Run by lazy { scenarioRun("pipeline_main") }
        private val truth: List<TruthRep> by lazy { truthReps("pipeline_main") }
        private val clean: SessionResult by lazy { analyseRun(sim) }
    }

    private fun repsOf(res: SessionResult): List<Rep> = res.sets.flatMap { it.reps }

    private fun approx(want: Double, got: Double?, rel: Double = 1e-6, tol: Double = 1e-12, what: String = "") {
        assertNotNull(got, what)
        assertTrue(abs(want - got) <= max(rel * abs(want), tol), "$what: want $want, got $got")
    }

    private fun mean(x: List<Double>) = x.sum() / x.size

    /** `run` with a new [raw] / [rateEstimated] / rows `[0, n)`. */
    private fun edited(run: Run, raw: ShortArray = run.raw, rateEstimated: Boolean = run.rateEstimated, n: Int = run.n) = Run(
        run.sampleIndex.copyOf(n), raw.copyOf(6 * n), run.gaps, run.statuses, run.rateHz, run.accRangeG,
        run.gyroRangeDps, rateEstimated, run.packetTimes,
    )

    /** Sample index of rep [i]'s low (label key). */
    private fun low(res: SessionResult, i: Int): Long = sim.sampleIndex[0] + repsOf(res)[i].iLow

    private fun nanMaxCol(m: Mat, col: Int): Double {
        var best = Double.NEGATIVE_INFINITY
        for (i in 0 until m.rows) if (!m[i, col].isNaN() && m[i, col] > best) best = m[i, col]
        return best
    }

    private fun nanArgMaxCol(m: Mat, col: Int): Int {
        var k = -1
        for (i in 0 until m.rows) if (!m[i, col].isNaN() && (k < 0 || m[i, col] > m[k, col])) k = i
        return k
    }

    private fun copyRep(r: Rep, peakPowerW: Double = r.peakPowerW, flags: MutableSet<String> = r.flags.toMutableSet()) = Rep(
        r.iLow, r.iTop, r.iTopEnd, r.iEnd, r.kind, r.hand, r.confidence, r.features, flags, r.powerW, peakPowerW,
        r.peakVelocityMs, r.workConJ, r.workEccJ, r.apexM, r.conDurationS, r.cycleS, r.path,
    )

    private fun withReps(s: SetResult, reps: List<Rep>) = SetResult(reps, s.iStart, s.iEnd, s.tStart, s.tEnd, s.restBeforeS)

    // ------------------------------------------------------------------ end to end
    @Test
    fun repCountAndKindsMatchTruth() {
        val reps = repsOf(clean)
        assertEquals(truth.map { it.kind }, reps.map { it.kind })
        assertEquals(truth.map { it.hand }, reps.map { it.hand })
        assertEquals(3, clean.sets.size)
        assertEquals(ALGORITHM_VERSION, clean.algorithmVersion)
        assertEquals("5", ALGORITHM_VERSION)
        assertTrue(reps.all { it.flags.isEmpty() })
    }

    @Test
    fun sessionSnatchPowerWithin5Percent() {
        val trueAvg = mean(truth.filter { it.kind == "snatch" }.map { it.powerW })
        val st = clean.metrics.byKind.getValue("snatch")
        assertEquals(16, st.n)
        approx(trueAvg, st.avg, rel = 0.05)
    }

    @Test
    fun pathsFilledInAthleteFrame() {
        for (r in repsOf(clean)) {
            val path = assertNotNull(r.path)
            assertEquals(3, path.cols)
            for (j in 0 until 3) assertTrue(abs(path[0, j]) <= 1e-8, "path starts at 0")
            approx(r.apexM, nanMaxCol(path, 2), rel = 0.0, tol = 0.02)
        }
        val snatch = repsOf(clean)[0] // snatch: forward then back up to the lockout above the low
        assertTrue(nanMaxCol(snatch.path!!, 0) > 0.2)
    }

    @Test
    fun durationAndSetMetrics() {
        approx((sim.n - 1) / sim.rateHz, clean.durationS)
        assertEquals(clean.sets.size, clean.setMetrics.size)
        assertEquals(
            listOf(mapOf("snatch:L" to 8), mapOf("swing:-" to 10), mapOf("snatch:R" to 8)),
            clean.setMetrics.map { it.repsByKindHand },
        )
    }

    @Test
    fun powerFloorFromConfig() {
        val res = analyseRun(sim, cfg = AnalysisConfig(powerFloorW = 1e6))
        assertEquals(0, res.metrics.qualifying)
        assertEquals(26, clean.metrics.qualifying)
    }

    /** The BMI160's gyro offset is commonly around 3 deg/s: it must not change the result, saved or live. */
    @ParameterizedTest
    @ValueSource(doubles = [3.0, -5.0])
    fun gyroOffsetDoesNotChangeTheResult(dps: Double) {
        val counts = Math.rint(dps * 32768 / sim.gyroRangeDps).toInt()
        val raw = ShortArray(sim.raw.size) {
            if (it % 6 < 3) sim.raw[it] else (sim.raw[it] + counts).coerceIn(-32768, 32767).toShort()
        }
        val run = edited(sim, raw)
        val live = LiveAnalyser(BellProfile(), AnalysisConfig(), run.rateHz, run.accRangeG, run.gyroRangeDps)
        val liveReps = ArrayList<RepEvent>()
        for (a in 0 until run.n step 100) {
            val b = minOf(run.n, a + 100)
            for (e in live.feed(run.sampleIndex[a], raw.copyOfRange(6 * a, 6 * b))) if (e is RepEvent) liveReps.add(e)
        }
        assertEquals(truth.map { it.kind to it.hand }, liveReps.map { it.kind to it.hand })
        val reps = repsOf(analyseRun(run))
        assertEquals(truth.map { it.kind to it.hand }, reps.map { it.kind to it.hand })
        for ((got, want) in reps.zip(repsOf(clean))) approx(want.powerW, got.powerW, rel = 0.02)
    }

    private fun powerErrors(res: SessionResult) = repsOf(res).zip(truth).map { (r, t) -> r.powerW / t.powerW - 1 }

    /** The worst rep was 1.6 % off when the power used the acceleration as measured. */
    @Test
    fun everyRepsPowerIsNearTheTruth() {
        val worst = powerErrors(clean).maxOf { abs(it) }
        assertTrue(worst < 0.006, "worst rep ${100 * worst} % off")
    }

    /**
     * An accelerometer offset of 40 mg, which turns with the bell: only the part that is constant
     * over a segment can be told and removed. The worst rep was 5.3 % off before (algorithm 4).
     */
    @ParameterizedTest
    @ValueSource(ints = [0, 1, 2])
    fun accelerometerOffsetCostsLessThanFourPercent(axis: Int) {
        for (sign in listOf(1, -1)) {
            val counts = sign * Math.rint(0.04 * 32768 / sim.accRangeG).toInt()
            val raw = ShortArray(sim.raw.size) {
                if (it % 6 != axis) sim.raw[it] else (sim.raw[it] + counts).coerceIn(-32768, 32767).toShort()
            }
            val res = analyseRun(edited(sim, raw))
            assertEquals(truth.map { it.kind to it.hand }, repsOf(res).map { it.kind to it.hand })
            val worst = powerErrors(res).maxOf { abs(it) }
            assertTrue(worst < 0.04, "axis $axis, sign $sign: worst rep ${100 * worst} % off")
        }
    }

    // ------------------------------------------------------------------ flags and labels
    /**
     * A 40-sample gap mid-concentric: that rep is flagged "gap" and left out of the power
     * statistics; every other rep keeps its kind and hand (truth), no flag, and its power.
     */
    @ParameterizedTest
    @ValueSource(ints = [4, 12]) // a snatch, a swing (mid-set)
    fun gapInsideARep(gapRep: Int) {
        val tr = truth[gapRep]
        val res = analyseRun(withGap(sim, (tr.iLow + tr.iTop) / 2, GAP_LEN))
        val reps = repsOf(res)
        val ref = repsOf(clean)
        assertEquals(truth.size, reps.size)
        assertEquals(truth.size, ref.size)
        assertContains(reps[gapRep].flags, "gap")
        for (i in reps.indices) {
            if (i == gapRep) continue
            assertEquals(Triple(truth[i].kind, truth[i].hand, emptySet<String>()), Triple(reps[i].kind, reps[i].hand, reps[i].flags.toSet()), "rep $i")
            // the bridged gap leaves a small tilt: the rep after it is up to 0.2 % higher or lower, and so its power
            approx(ref[i].powerW, reps[i].powerW, rel = 2.5e-3, what = "rep $i power")
        }
        val others = ref.filterIndexed { i, c -> c.kind == tr.kind && i != gapRep }.map { it.powerW }
        assertEquals(others.size, res.metrics.byKind.getValue(tr.kind).n)
        approx(mean(others), res.metrics.byKind.getValue(tr.kind).avg, rel = 2.5e-3)
    }

    @Test
    fun saturatedSampleFlaggedAndCounted() {
        val tr = truth[SAT_REP]
        val raw = sim.raw.copyOf()
        raw[6 * ((tr.iLow + tr.iTop) / 2)] = Short.MAX_VALUE
        val res = analyseRun(edited(sim, raw = raw))
        val reps = repsOf(res)
        assertEquals(setOf("saturated"), reps[SAT_REP].flags.toSet())
        assertTrue(reps.withIndex().all { (i, r) -> i == SAT_REP || r.flags.isEmpty() })
        assertEquals(16, res.metrics.byKind.getValue("snatch").n)
    }

    @Test
    fun labelsOverrideClassifier() {
        val res = analyseRun(
            sim,
            labels = mapOf(
                low(clean, 3) to RepLabel(kind = "other"),
                low(clean, 20) + 40 to RepLabel(hand = "L"), // 0.1 s off
                low(clean, 9) to RepLabel(kind = "snatch", hand = "R"),
            ),
        )
        val reps = repsOf(res)
        assertEquals("other" to "-", reps[3].kind to reps[3].hand)
        assertContains(reps[3].flags, "relabelled")
        assertEquals("snatch" to "L", reps[20].kind to reps[20].hand)
        assertContains(reps[20].flags, "relabelled")
        assertEquals("snatch" to "R", reps[9].kind to reps[9].hand)
        assertEquals(3, reps.count { "relabelled" in it.flags })
        assertEquals(16, res.metrics.byKind.getValue("snatch").n) // -1 (rep 3) +1 (rep 9)
        assertEquals(1, res.metrics.repsByKindHand["other:-"])
        assertEquals(8, res.metrics.repsByKindHand["snatch:L"]) // 7 left + rep 20
        val e = assertFailsWith<IllegalArgumentException> { analyseRun(sim, labels = mapOf(low(clean, 0) to RepLabel(kind = "clean"))) }
        assertEquals("label for rep 0: kind 'clean' not in ('snatch', 'swing', 'other')", e.message)
    }

    /** Hand L / R / ? only for a snatch; "-" only for swing / other. */
    @Test
    fun labelsRejectHandInconsistentWithKind() {
        val labels = listOf(
            RepLabel("swing", "L"), RepLabel("other", "?"),
            RepLabel(hand = "R"), // rep 9 is a swing
            RepLabel("snatch", "-"), RepLabel("snatch", "X"),
        )
        for (label in labels) {
            val e = assertFailsWith<IllegalArgumentException>(label.toString()) { analyseRun(sim, labels = mapOf(low(clean, 9) to label)) }
            assertContains(e.message!!, "hand")
        }
        val e = assertFailsWith<IllegalArgumentException> { analyseRun(sim, labels = mapOf(low(clean, 9) to RepLabel("snatch", "-"))) }
        assertEquals("label for rep 9: hand '-' invalid for kind 'snatch' (allowed: ('L', 'R', '?'))", e.message)
        val e2 = assertFailsWith<IllegalArgumentException> { analyseRun(sim, labels = mapOf(low(clean, 9) to RepLabel("swing", "L"))) }
        assertEquals("label for rep 9: hand 'L' invalid for kind 'swing' (allowed: ('-',))", e2.message)
    }

    @Test
    fun labelFarFromAnyLowIgnored() {
        val res = analyseRun(sim, labels = mapOf(low(clean, 9) + 130 to RepLabel(kind = "other"))) // 0.32 s off
        assertFalse(repsOf(res).any { "relabelled" in it.flags })
    }

    /**
     * Labels are keyed by the low's sample index: a re-analysis that finds one rep fewer (rep 1
     * lost in a 1.5 s gap) or one more (the other way round) keeps each label on its rep, although
     * the rep's display index shifts by one.
     */
    @ParameterizedTest
    @ValueSource(strings = ["clean", "gapped"])
    fun labelsFollowTheirRepWhenTheRepCountChanges(labelledOn: String) {
        val tr = truth[1]
        val gappedRun = withGap(sim, tr.iLow - 100, 600)
        val gapped = analyseRun(gappedRun)
        assertEquals(repsOf(clean).size - 1, repsOf(gapped).size)
        val (src, dstRun) = if (labelledOn == "clean") clean to gappedRun else gapped to sim
        val target = repsOf(src).first { it.iLow > truth[12].iLow } // a swing
        val res = analyseRun(dstRun, labels = mapOf(sim.sampleIndex[0] + target.iLow to RepLabel(kind = "other")))
        val relabelled = repsOf(res).filter { "relabelled" in it.flags }
        assertEquals(1, relabelled.size)
        assertTrue(abs(relabelled[0].iLow - target.iLow) <= 4)
        assertEquals("other", relabelled[0].kind)
        val iSrc = repsOf(src).indexOf(target)
        assertEquals(iSrc + if (labelledOn == "clean") -1 else 1, repsOf(res).indexOf(relabelled[0]))
    }

    // ------------------------------------------------------------------ summary
    /** No NaN or infinity anywhere (Python's `json.dumps(..., allow_nan=False)`). */
    private fun assertJsonSafe(e: JsonElement, what: String = "summary") {
        when (e) {
            is JsonObject -> for ((k, v) in e) assertJsonSafe(v, "$what.$k")
            is JsonArray -> for ((i, v) in e.withIndex()) assertJsonSafe(v, "$what[$i]")
            is JsonPrimitive -> if (e !is JsonNull && !e.isString && e.content != "true" && e.content != "false") {
                assertTrue(e.content.toDouble().isFinite(), "$what: ${e.content}")
            }
        }
    }

    @Test
    fun summaryIsJsonSafe() {
        val s = clean.summary()
        assertJsonSafe(s)
        assertEquals(s, Json.parseToJsonElement(s.toString()))
        assertEquals("5", s["algorithm_version"]!!.jsonPrimitive.content)
        assertEquals(26, s["reps"]!!.jsonArray.size)
        assertEquals(3, s["sets"]!!.jsonArray.size)
        val rep = s["reps"]!!.jsonArray[0].jsonObject
        for (k in listOf("index", "set", "t_low", "kind", "hand", "power_w", "peak_power_w", "peak_velocity_ms", "apex_m", "flags", "features")) {
            assertContains(rep.keys, k)
        }
        assertFalse("path" in rep)
        assertEquals(16, s["metrics"]!!.jsonObject["by_kind"]!!.jsonObject["snatch"]!!.jsonObject["n"]!!.jsonPrimitive.int)
    }

    @Test
    fun summaryNanBecomesNone() {
        val sets = clean.sets.map { withReps(it, it.reps) }.toMutableList()
        val rep = copyRep(sets[0].reps[0], peakPowerW = Double.NaN, flags = linkedSetOf("low_conf", "gap"))
        sets[0] = withReps(sets[0], listOf(rep) + sets[0].reps.drop(1))
        val res = SessionResult(clean.calib, sets, clean.metrics, clean.durationS, clean.warnings, clean.algorithmVersion, clean.setMetrics, clean.t)
        val s = res.summary()
        val r0 = s["reps"]!!.jsonArray[0].jsonObject
        assertEquals(JsonNull, r0["peak_power_w"])
        assertEquals(listOf("gap", "low_conf"), r0["flags"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertJsonSafe(s)
    }

    // ------------------------------------------------------------------ warnings / calibration
    @Test
    fun nominalRateWarning() {
        assertFalse(clean.warnings.any { "nominal" in it })
        val res = analyseRun(edited(sim, rateEstimated = false))
        assertContains(res.warnings, "sample rate nominal (no status data)")
        assertEquals(WARN_NOMINAL_RATE, "sample rate nominal (no status data)")
    }

    @Test
    fun priorCalibrationCarriedOver() {
        val run = scenarioRun("no_still_seed3")
        assertFailsWith<CalibrationError> { analyseRun(run) }
        val res = analyseRun(run, priorCalib = clean.calib)
        assertContains(res.warnings, "calibration carried over from previous run")
        for (j in 0 until 3) approx(clean.calib.gyroBias[j], res.calib.gyroBias[j])
    }

    /** Review Focus 2: tiny runs end in CalibrationError (an empty one in IllegalArgumentException, as Python), never an index or arithmetic error. */
    @Test
    fun tinyRunsDoNotCrash() {
        val run = scenarioRun("swings")
        val e0 = assertFailsWith<IllegalArgumentException> { analyseRun(edited(run, n = 0)) }
        assertFalse(e0 is CalibrationError)
        assertFailsWith<IllegalArgumentException> { analyseRun(edited(run, n = 0), priorCalib = clean.calib) }
        for (n in listOf(1, 10)) {
            assertFailsWith<CalibrationError>("$n samples") { analyseRun(edited(run, n = n)) }
            // with a previous run's calibration: an empty analysis, as Python
            val res = analyseRun(edited(run, n = n), priorCalib = clean.calib)
            assertEquals(emptyList(), res.sets)
            assertEquals(listOf(WARN_CARRIED_CALIBRATION), res.warnings)
            approx((n - 1) / run.rateHz, res.durationS)
            assertEquals(0, res.summary()["reps"]!!.jsonArray.size)
        }
    }

    // ------------------------------------------------------------------ markers
    @Test
    fun mapMarkersCases() {
        val pt = sim.packetTimes
        val (ms0, i0) = pt[3][0] to pt[3][1]
        val ms1 = pt[4][0]
        val mid = ms0 + 0.25 * (ms1 - ms0)
        val got = mapMarkers(sim, listOf(ms0 to "a", mid to "b", ms0 - 10_000.0 to "early"))
        assertEquals(i0.toLong() to "a", got[0])
        assertEquals(Math.rint(i0 + (mid - ms0) / 1000.0 * sim.rateHz).toLong() to "b", got[1])
        // before the first packet: extrapolated from the first packet
        val (firstMs, firstI) = pt[0][0] to pt[0][1]
        assertEquals(Math.rint(firstI + (ms0 - 10_000.0 - firstMs) / 1000.0 * sim.rateHz).toLong() to "early", got[2])
        val noPackets = Run(sim.sampleIndex, sim.raw, sim.gaps, sim.statuses, sim.rateHz, sim.accRangeG, sim.gyroRangeDps, sim.rateEstimated, emptyArray())
        assertEquals(emptyList(), mapMarkers(noPackets, listOf(1.0 to "x")))
    }

    // ------------------------------------------------------------------ I4: acc scale
    /**
     * An accelerometer reading `scale` x specific force (0.95, 0.97, 1.03, 1.05): calibration
     * measures |g| at rest and the pipeline divides it out (the warning stays), so reps, kinds and
     * power match truth.
     */
    @ParameterizedTest
    @ValueSource(strings = ["acc_scale_095", "acc_scale_097", "acc_scale_103", "acc_scale_105"])
    fun accelerometerScaleErrorCorrected(scenario: String) {
        val truth = truthReps(scenario)
        val res = analyseRun(scenarioRun(scenario))
        assertEquals(truth.map { it.kind to it.hand }, repsOf(res).map { it.kind to it.hand })
        assertTrue(res.warnings.any { "accelerometer magnitude" in it }, res.warnings.toString())
        for (kind in listOf("swing", "snatch")) {
            approx(mean(truth.filter { it.kind == kind }.map { it.powerW }), res.metrics.byKind.getValue(kind).avg, rel = 0.02, what = kind)
        }
    }

    // ------------------------------------------------------------------ I1: parked yaw
    /**
     * The bell parked (and calibrated) turned about its own up axis: the rest-based forward is off
     * by the yaw, the θ plane comes from the motion, so every rep is found and classified.
     * Scenario `parked_yaw_<calibration>_<between the sets>_<end>` (yaws in degrees).
     */
    @ParameterizedTest
    @ValueSource(strings = [
        "parked_yaw_45_45_45", "parked_yaw_70_70_70", "parked_yaw_85_85_85", "parked_yaw_120_120_120",
        "parked_yaw_180_0_0", "parked_yaw_0_120_0",
    ])
    fun bellParkedTurned(scenario: String) {
        val truth = truthReps(scenario)
        val res = analyseRun(scenarioRun(scenario))
        assertEquals(truth.map { it.kind to it.hand }, repsOf(res).map { it.kind to it.hand })
        assertEquals(18, truth.size)
        assertEquals(2, res.sets.size)
        for (kind in listOf("swing", "snatch")) {
            approx(mean(truth.filter { it.kind == kind }.map { it.powerW }), res.metrics.byKind.getValue(kind).avg, rel = 0.02, what = kind)
        }
        for (r in repsOf(res)) approx(r.apexM, nanMaxCol(r.path!!, 2), rel = 0.0, tol = 0.02) // paths: forward from the motion, apex in z
        val swing = repsOf(res)[0].path!!
        assertTrue(swing[nanArgMaxCol(swing, 2), 0] > 0.6) // the swing top is in front
    }

    // ------------------------------------------------------------------ I3: calibration
    /**
     * The recording starts moving (0.5 s on the floor, then swings): the first still window comes
     * after the first set; the samples before it are analysed (orientation integrated backwards)
     * and a warning says how long they last.
     */
    @Test
    fun repsBeforeTheCalibrationWindow() {
        val run = scenarioRun("calibration_after_set")
        val truth = truthReps("calibration_after_set")
        val res = analyseRun(run)
        assertEquals(truth.map { it.kind }, repsOf(res).map { it.kind })
        assertEquals(List(12) { "swing" }, truth.map { it.kind })
        val s0 = res.calib.still.first / run.rateHz
        assertTrue(s0 > 8.0, "$s0")
        assertContains(res.warnings, preCalibrationWarning(res.calib, run.rateHz).single())
        for ((_, st) in res.metrics.byKind) approx(mean(truth.map { it.powerW }), st.avg, rel = 0.02)
        val plain = analyseRun(scenarioRun("short_swings"))
        assertFalse(plain.warnings.any { "before the calibration" in it })
    }

    @Test
    fun preCalibrationWarningText() {
        val calib = clean.calib
        assertEquals(emptyList(), preCalibrationWarning(calib.copy(still = 400..1199), 400.0))
        assertEquals(
            listOf("1.0 s of data before the calibration window (orientation integrated backwards from it)"),
            preCalibrationWarning(calib.copy(still = 401..1200), 400.0),
        )
        // Python formats the exact binary value, ties to even: 2.25 -> "2.2", 2.75 -> "2.8"
        assertContains(preCalibrationWarning(calib.copy(still = 900..1699), 400.0)[0], "2.2 s of data")
        assertContains(preCalibrationWarning(calib.copy(still = 1100..1899), 400.0)[0], "2.8 s of data")
        assertEquals(1.0, PRE_CALIBRATION_WARN_S)
    }

    private val reconnectRun by lazy { scenarioRun("reconnect") }
    private val reconnectTruth by lazy { truthReps("reconnect") }

    /** The reconnect session, its analysis and the same session cut in the middle of rep 6. */
    private fun reconnect(): Triple<SessionResult, Run, List<TruthRep>> {
        val tr = reconnectTruth[6]
        val (run2, truth2) = crop(reconnectRun, reconnectTruth, (tr.iLow + tr.iTop) / 2)
        return Triple(analyseRun(reconnectRun), run2, truth2)
    }

    /**
     * A run that starts mid-set (a reconnect) and holds a rest later: every rep after the cut is
     * found, with or without the previous run's calibration.
     */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun reconnectMidSetWithALaterRest(withPrior: Boolean) {
        val (first, run2, truth2) = reconnect()
        val res = analyseRun(run2, priorCalib = if (withPrior) first.calib else null)
        assertEquals(15, truth2.size)
        assertEquals(truth2.map { it.kind }, repsOf(res).map { it.kind })
        for ((r, t) in repsOf(res).zip(truth2)) approx(t.apexM, r.apexM, rel = 0.0, tol = 0.05)
        approx(mean(truth2.map { it.powerW }), mean(repsOf(res).map { it.powerW }), rel = 0.02)
    }

    /** With a prior calibration, its mounting is kept; gyro bias and q0 come from the run's own still window. */
    @Test
    fun priorCalibrationKeepsMounting() {
        val (first, run2, _) = reconnect()
        val prior = first.calib.copy(gyroBias = DoubleArray(3) { first.calib.gyroBias[it] + 0.01 })
        val res = analyseRun(run2, priorCalib = prior)
        val own = analyseRun(run2)
        assertTrue(res.calib.upS.contentEquals(prior.upS))
        assertTrue(res.calib.outS.contentEquals(prior.outS))
        assertTrue(res.calib.leverArmS.contentEquals(prior.leverArmS))
        for (j in 0 until 3) approx(own.calib.gyroBias[j], res.calib.gyroBias[j])
        assertEquals(own.calib.still, res.calib.still)
        assertFalse(WARN_CARRIED_CALIBRATION in res.warnings)
    }

    /**
     * A run that starts just before a swing top and holds no still window at all (the set ends
     * with a 1.5 s rest): with the previous run's calibration, q0 is seeded at the first static
     * samples and integrated backwards, so every rep after the cut is found with its apex and top tilt.
     */
    @Test
    fun reconnectMidSwingWithoutStillWindow() {
        val run = scenarioRun("reconnect_short_rest")
        val truth = truthReps("reconnect_short_rest")
        val first = analyseRun(run)
        val (run2, truth2) = crop(run, truth, truth[5].iTop - 40)
        assertFailsWith<CalibrationError> { analyseRun(run2) }
        val res = analyseRun(run2, priorCalib = first.calib)
        assertContains(res.warnings, WARN_CARRIED_CALIBRATION)
        assertEquals(6, truth2.size)
        assertEquals(truth2.map { it.kind }, repsOf(res).map { it.kind })
        for ((r, t) in repsOf(res).zip(truth2)) {
            approx(t.apexM, r.apexM, rel = 0.0, tol = 0.05)
            approx(90.0, r.features.getValue("top_tilt_deg"), rel = 0.0, tol = 3.0)
        }
        approx(mean(truth2.map { it.powerW }), mean(repsOf(res).map { it.powerW }), rel = 0.02)
    }

    // ------------------------------------------------------------------ I2: long gaps
    private val gapSim by lazy { scenarioRun("swing_snatch") }
    private val gapTruth by lazy { truthReps("swing_snatch") }

    /**
     * A gap too long to bridge (> 0.25 s) mid-concentric: the tilt error after it is estimated and
     * corrected, so the later reps keep their kind and are not flagged (a rep whose low the gap
     * swallowed starts at its edge and is flagged "gap").
     */
    @ParameterizedTest
    @ValueSource(strings = ["0.5,4", "1.0,4", "1.0,17"])
    fun unbridgedGapTiltCorrected(param: String) {
        val (gapS, rep) = param.split(",").let { it[0].toDouble() to it[1].toInt() }
        val tr = gapTruth[rep]
        val i0 = (tr.iLow + tr.iTop) / 2
        val n = (gapS * 400).toInt()
        val res = analyseRun(withGap(gapSim, i0, n))
        val after = repsOf(res).filter { it.iLow > i0 + n && "gap" !in it.flags }
        val trueAfter = gapTruth.filter { it.iLow > i0 + n + 4 }
        assertEquals(trueAfter.map { it.kind to it.hand }, after.map { it.kind to it.hand })
        assertTrue(after.all { it.flags.isEmpty() })
        for ((r, t) in after.zip(trueAfter)) {
            approx(t.powerW, r.powerW, rel = 0.03)
            approx(t.apexM, r.apexM, rel = 0.0, tol = 0.05)
        }
        assertTrue(repsOf(res).any { "gap" in it.flags })
    }

    /**
     * When the tilt error is not corrected (forced: no correction iteration allowed, Python's
     * monkeypatched GAP_TILT_MAX_ITER = 0), every rep from the gap to the next static window is
     * flagged "orientation" and "low_conf" (classification kept as computed; still counted).
     */
    @Test
    fun unbridgedGapWithoutCorrectionFlagsOrientation() {
        val tr = gapTruth[4]
        val i0 = (tr.iLow + tr.iTop) / 2
        val bell = BellProfile()
        val cfg = AnalysisConfig()
        val (calib, imu, warnings) = calibrateRun(scaleRun(withGap(gapSim, i0, 200)), bell, cfg.calibration, null)
        val m = motionStagesWith(imu, calib, bell, cfg, null, null, false, gapTiltMaxIter = 0)
        val reps = repsOf(sessionResult(imu, calib, m, warnings, cfg, null, BellProfile()))
        val flagged = reps.indices.filter { "orientation" in reps[it].flags }
        assertEquals((4 until 12).toList(), flagged)
        assertTrue(flagged.all { "low_conf" in reps[it].flags })
        assertTrue(reps.drop(12).all { it.flags.isEmpty() })
    }

    /**
     * The same before the calibration window (integrated backwards through the gap): the reps
     * before the gap are corrected.
     */
    @Test
    fun unbridgedGapBeforeCalibrationWindowCorrected() {
        val truth = truthReps("calibration_late")
        val tr = truth[6]
        val i0 = (tr.iLow + tr.iTop) / 2
        val res = analyseRun(withGap(scenarioRun("calibration_late"), i0, 200))
        assertTrue(res.calib.still.first > i0)
        val before = repsOf(res).filter { it.iEnd < i0 }
        assertEquals(List(6) { "swing" }, before.map { it.kind })
        assertTrue(before.all { it.flags.isEmpty() })
        for ((r, t) in before.zip(truth)) approx(t.apexM, r.apexM, rel = 0.0, tol = 0.05)
    }

    // ------------------------------------------------------------------ I6: short lockouts
    /** A 0.12 s lockout is a hand-held window: the snatches keep their kind, hand and power. */
    @Test
    fun shortLockoutStillASnatch() {
        val truth = truthReps("lockout_012")
        val res = analyseRun(scenarioRun("lockout_012"))
        assertEquals(List(8) { "snatch" to "R" }, repsOf(res).map { it.kind to it.hand })
        assertTrue(repsOf(res).all { setOf("low_conf").containsAll(it.flags) })
        approx(mean(truth.map { it.powerW }), res.metrics.byKind.getValue("snatch").avg, rel = 0.02)
    }

    /**
     * A lockout too short to see (< 0.1 s static): the integration between wrong anchors gives an
     * impossible apex or speed. Such reps are flagged "implausible" (and "low_conf") and left out
     * of the power statistics.
     */
    @ParameterizedTest
    @ValueSource(strings = ["lockout_008", "lockout_005"])
    fun tooShortLockoutFlaggedImplausible(scenario: String) {
        val res = analyseRun(scenarioRun(scenario))
        val reps = repsOf(res)
        val bad = reps.filter { it.apexM > 2.2 || it.apexM < 0 || it.peakVelocityMs > 6.0 }
        assertTrue(bad.isNotEmpty(), "the setup must produce impossible reps")
        assertTrue(bad.all { it.flags.containsAll(setOf("implausible", "low_conf")) })
        assertTrue(reps.filter { it !in bad }.none { "implausible" in it.flags })
        val kept = reps.filter { (it.kind == "snatch" || it.kind == "swing") && it !in bad }
        assertEquals(kept.size, res.metrics.byKind.values.sumOf { it.n })
    }

    /** An implausible rep (forced: its peak velocity) is flagged and dropped from the stats. */
    @Test
    fun implausibleExcludedFromPowerStats() {
        val reps = repsOf(clean)
        val r = reps[0]
        val n = clean.t.size
        val m = repMetrics(
            RepSegment(r.iLow, r.iTop, r.iTopEnd, r.iEnd), clean.t, Mat(n, 3, DoubleArray(3 * n) { 7.0 }), Mat(n, 3),
            DoubleArray(n), BooleanArray(n) { true }, BooleanArray(n),
        )
        assertContains(m.flags, "implausible")
        val s0 = withReps(clean.sets[0], listOf(copyRep(reps[0], flags = mutableSetOf("implausible", "low_conf"))) + clean.sets[0].reps.drop(1))
        val sm = setMetrics(s0)
        assertEquals(clean.sets[0].reps.size - 1, sm.byKind.getValue("snatch").n)
        assertEquals(clean.sets[0].reps.size, sm.repsByKindHand["snatch:L"])
    }

    @Test
    fun constants() {
        assertEquals(listOf("snatch", "swing", "other"), KINDS)
        assertEquals(listOf("L", "R", "?"), SNATCH_HANDS)
        assertEquals("calibration carried over from previous run", WARN_CARRIED_CALIBRATION)
        assertEquals(0.3, LABEL_MATCH_S)
        assertEquals(listOf(0.5, 0.1, 2.0), listOf(GAP_TILT_MIN_S, GAP_TILT_STATIC_S, GAP_TILT_RESIDUAL_DEG))
        assertEquals(3, GAP_TILT_MAX_ITER)
        assertEquals(0.2, GAP_TILT_STEP_DEG)
    }
}
