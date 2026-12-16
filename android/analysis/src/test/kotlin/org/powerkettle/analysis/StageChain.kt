package org.powerkettle.analysis

import java.io.File
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The stages of the Python chain (`make_oracle.write_stages`) computed by the Kotlin port. */
class Chain(
    val imu: ImuData, val calib: Calibration, val q: Mat, val bias: Mat, val kin: Kinematics,
    val rawAnchors: List<Anchor>, val anchors: List<Anchor>, val v: Mat, val pos: Mat, val p: DoubleArray,
    val stretches: List<Stretch>,
)

/** The first run of a scenario's recording (`run.pkraw`). */
fun scenarioRun(scenario: String): Run =
    toRecording(readRawLog(File(File(Oracle.dir, scenario), "run.pkraw").readBytes())).runs[0]

/** Scale, calibrate, orientation, kinematics, anchors, v / pos, `refineRests`, v / pos / power again. */
fun runChain(scenario: String): Chain {
    val imu = scaleRun(scenarioRun(scenario))
    val bell = BellProfile()
    val calib = calibrate(imu, bell)
    val o = estimateOrientation(imu, calib)
    val kin = comAcceleration(imu, o.q, calib, o.bias)
    val cfg = AnchorConfig()
    val (raw, stretches) = detectAnchorsAndForwards(imu, o.q, kin, calib, cfg)
    val v0 = segmentVelocity(kin.aCom, imu.t, raw)
    val pos0 = segmentPosition(v0, imu.t, raw)
    val anchors = refineRests(raw, pos0, cfg)
    val v = segmentVelocity(kin.aCom, imu.t, anchors)
    val pos = segmentPosition(v, imu.t, anchors)
    return Chain(imu, calib, o.q, o.bias, kin, raw, anchors, v, pos, power(kin.aCom, v, bell.massKg), stretches)
}

/** One simulated rep of a scenario's `truth.json`. */
class TruthRep(
    val iLow: Int, val iTop: Int, val iTopEnd: Int, val iEnd: Int, val kind: String, val hand: String,
    val powerW: Double, val apexM: Double, val peakVelocity: Double,
)

fun truthReps(scenario: String): List<TruthRep> =
    Oracle.json(scenario, "truth.json").jsonObject["reps"]!!.jsonArray.map {
        val r = it.jsonObject
        TruthRep(
            r["i_low"]!!.jsonPrimitive.int, r["i_top"]!!.jsonPrimitive.int, r["i_top_end"]!!.jsonPrimitive.int,
            r["i_end"]!!.jsonPrimitive.int, r["kind"]!!.jsonPrimitive.content, r["hand"]!!.jsonPrimitive.content,
            r["power_w"]!!.jsonPrimitive.double, r["apex_m"]!!.jsonPrimitive.double,
            r["peak_velocity"]!!.jsonPrimitive.double,
        )
    }

/** The simulated sets of a scenario: (i_start, i_end). */
fun truthSets(scenario: String): List<Pair<Int, Int>> =
    Oracle.json(scenario, "truth.json").jsonObject["sets"]!!.jsonArray.map {
        it.jsonArray[0].jsonPrimitive.int to it.jsonArray[1].jsonPrimitive.int
    }

/** `run` with rows [i0, i0 + n) dropped (as a BLE gap); `test_pipeline.with_gap`. */
fun withGap(run: Run, i0: Int, n: Int): Run {
    val keep = (0 until run.n).filter { it < i0 || it >= i0 + n }
    val raw = ShortArray(keep.size * 6)
    for ((k, r) in keep.withIndex()) System.arraycopy(run.raw, 6 * r, raw, 6 * k, 6)
    val first = run.sampleIndex[0]
    return Run(
        LongArray(keep.size) { run.sampleIndex[keep[it]] }, raw, listOf((first + i0 - 1) to (first + i0 + n)),
        run.statuses, run.rateHz, run.accRangeG, run.gyroRangeDps, run.rateEstimated, run.packetTimes,
    )
}

/**
 * `simulate.crop`: `run` and `truth` from row [i0] on, as a recording that starts there (sample
 * indices re-based to 0, statuses and packet times before the cut dropped, the rate
 * re-estimated from the rest; truth reps whose low precedes the cut dropped).
 */
fun crop(run: Run, truth: List<TruthRep>, i0: Int): Pair<Run, List<TruthRep>> {
    val statuses = run.statuses.filter { it.sampleIndex > i0 }.map { it.copy(sampleIndex = it.sampleIndex - i0) }
    val span = if (statuses.isEmpty()) 0.0 else (statuses.last().timeUs - statuses.first().timeUs) / 1e6
    val estimated = statuses.size >= 2 && span >= MIN_RATE_SPAN_S
    val n = run.n - i0
    val run2 = Run(
        LongArray(n) { run.sampleIndex[i0 + it] - i0 }, run.raw.copyOfRange(6 * i0, run.raw.size), emptyList(),
        statuses, if (estimated) estimateRate(statuses, run.rateHz) else run.rateHz, run.accRangeG,
        run.gyroRangeDps, estimated,
        run.packetTimes.filter { it[1] >= i0 }.map { doubleArrayOf(it[0], it[1] - i0) }.toTypedArray(),
    )
    val reps = truth.filter { it.iLow >= i0 }.map {
        TruthRep(it.iLow - i0, it.iTop - i0, it.iTopEnd - i0, it.iEnd - i0, it.kind, it.hand, it.powerW, it.apexM, it.peakVelocity)
    }
    return run2 to reps
}

/**
 * Rep count, kinds and hands equal to the simulator's truth; power within 10 % of the truth's
 * (the rep of [GAP_REP]: reported and flagged "gap" only).
 */
fun assertRepsMatchTruth(sc: String, result: SessionResult) {
    val truth = truthReps(sc)
    val reps = result.sets.flatMap { it.reps }
    val gap = GAP_REP[sc]
    assertEquals(truth.size, reps.size, "$sc rep count")
    if (gap != null) assertTrue("gap" in reps[gap].flags, "$sc rep $gap flags ${reps[gap].flags}")
    val compared = truth.indices.filter { it != gap }
    assertEquals(compared.map { truth[it].kind }, compared.map { reps[it].kind }, "$sc kinds")
    assertEquals(compared.map { truth[it].hand }, compared.map { reps[it].hand }, "$sc hands")
    for (k in compared) {
        val t = truth[k]
        assertTrue(abs(reps[k].powerW - t.powerW) <= 0.1 * t.powerW, "$sc rep $k power ${reps[k].powerW} vs truth ${t.powerW}")
    }
}

/**
 * Rows of each stretch of [stretches] split at an unbridged gap, with the rests on either side
 * (velocity there is integrated towards the stretch's anchors), in a run of [n] rows.
 */
fun splitRows(stretches: List<Stretch>, n: Int): List<IntRange> {
    val out = ArrayList<IntRange>()
    var k = 0
    while (k < stretches.size) {
        var e = k + 1
        while (e < stretches.size && stretches[e].afterGap) e++
        if (e > k + 1) out.add((if (k > 0) stretches[k - 1].s1 else 0) until (if (e < stretches.size) stretches[e].s0 else n))
        k = e
    }
    return out
}

/** True for a row outside every range of [ranges]. */
fun outside(ranges: List<IntRange>): (Int) -> Boolean = { i -> ranges.none { i in it } }

/** The anchors (i0, i1, kind) of [anchors] that lie wholly outside [ranges]. */
fun anchorsOutside(anchors: List<Triple<Int, Int, String>>, ranges: List<IntRange>) =
    anchors.filter { a -> ranges.none { a.first <= it.last && a.second >= it.first } }

/**
 * The lows and tops of [anchors] in [rows] against the truth reps of [sc] with their low there:
 * a top within 20 samples of each rep's top and no other top; a low within 20 samples of each
 * rep's low and end (the next low, or the final backswing before the set-down) and no other low.
 */
fun assertAnchorsMatchTruth(sc: String, anchors: List<Anchor>, rows: IntRange) {
    val truth = truthReps(sc).filter { it.iLow in rows }
    val lows = anchors.filter { it.kind == AnchorKind.LOW && it.i0 in rows }.map { it.i0 }
    val tops = anchors.filter { (it.kind == AnchorKind.TOP_SWING || it.kind == AnchorKind.TOP_LOCKOUT) && it.i0 in rows }.map { it.i0 }
    val wantLows = (truth.map { it.iLow } + truth.map { it.iEnd }).distinct().sorted()
    assertEquals(wantLows.size, lows.size, "$sc lows in $rows: $lows vs truth $wantLows")
    for ((k, w) in wantLows.withIndex()) assertTrue(abs(lows[k] - w) <= 20, "$sc low ${lows[k]} vs truth $w")
    assertEquals(truth.size, tops.size, "$sc tops in $rows: $tops vs truth ${truth.map { it.iTop }}")
    for ((k, r) in truth.withIndex()) assertTrue(abs(tops[k] - r.iTop) <= 20, "$sc top ${tops[k]} vs truth ${r.iTop}")
}

/**
 * The reps live sends for [sc] against its truth: count, kinds, hands and path (the rep of
 * [GAP_REP]: flagged "gap" only).
 */
fun assertLiveRepsMatchTruth(sc: String, events: List<LiveEvent>) {
    val truth = truthReps(sc)
    val reps = events.filterIsInstance<RepEvent>()
    val gap = GAP_REP[sc]
    assertEquals(truth.size, reps.size, "$sc live rep count (kinds ${reps.map { it.kind + it.hand }})")
    if (gap != null) assertTrue("gap" in reps[gap].flags, "$sc live rep $gap flags ${reps[gap].flags}")
    for ((k, e) in reps.withIndex()) {
        if (k == gap) continue
        assertEquals(truth[k].kind to truth[k].hand, e.kind to e.hand, "$sc live rep $k kind, hand")
        assertRepPathMatchesTruth("$sc live rep $k path", sc, e, truth[k])
    }
}

/** Relative tolerance of a path's forward excursion against the truth's (the unsplit `snatch_lr` reaches 13 %). */
const val PATH_FORWARD_REL_TOL = 0.15

/** Largest lateral displacement of a path in m (the truth's is 0; unsplit scenarios reach 0.013 m). */
const val PATH_LATERAL_MAX_M = 0.05

private val truthPos = HashMap<String, NpyArray>()

/**
 * (forward excursion: max - min, largest |lateral|) in m of the simulator's COM over rows
 * [i0, i1] relative to row i0, in the athlete frame of the truth (`truth/pos.npy` along
 * `truth/forward_w.json`, lateral = z x forward).
 */
fun truthPathExtent(sc: String, i0: Int, i1: Int): Pair<Double, Double> {
    val pos = truthPos.getOrPut(sc) { Oracle.npy(sc, "truth/pos.npy") }.doubles
    val f = Oracle.json(sc, "truth/forward_w.json").jsonArray.map { it.jsonPrimitive.double }
    var lo = Double.POSITIVE_INFINITY
    var hi = Double.NEGATIVE_INFINITY
    var lat = 0.0
    for (i in i0..i1) {
        val dx = pos[3 * i] - pos[3 * i0]
        val dy = pos[3 * i + 1] - pos[3 * i0 + 1]
        val x = dx * f[0] + dy * f[1]
        lo = minOf(lo, x)
        hi = maxOf(hi, x)
        lat = maxOf(lat, abs(-dx * f[1] + dy * f[0]))
    }
    return (hi - lo) to lat
}

/**
 * A path's forward excursion (max - min of [xs], NaN skipped) within PATH_FORWARD_REL_TOL of the
 * truth's over rows [i0, i1], and its lateral displacement ([ys], if given) at most
 * PATH_LATERAL_MAX_M.
 */
fun assertPathMatchesTruth(what: String, sc: String, xs: List<Double>, ys: List<Double>?, i0: Int, i1: Int) {
    val (fwd, _) = truthPathExtent(sc, i0, i1)
    val x = xs.filter { !it.isNaN() }
    val got = x.max() - x.min()
    assertTrue(abs(got - fwd) <= PATH_FORWARD_REL_TOL * fwd, "$what forward excursion $got vs truth $fwd")
    if (ys != null) {
        val lat = ys.filter { !it.isNaN() }.maxOf { abs(it) }
        assertTrue(lat <= PATH_LATERAL_MAX_M, "$what lateral $lat m")
    }
}

/** A batch rep's path ([Rep.path], athlete frame x, y) against the truth rep [tr] (rows iLow..iEnd). */
fun assertRepPathMatchesTruth(what: String, sc: String, rep: Rep, tr: TruthRep) {
    val p = rep.path!!
    assertPathMatchesTruth(what, sc, List(p.rows) { p[it, 0] }, List(p.rows) { p[it, 1] }, tr.iLow, tr.iEnd)
}

/** A live rep's path ([RepEvent.path], x and z, low to the end of the top) against the truth rep [tr]. */
fun assertRepPathMatchesTruth(what: String, sc: String, rep: RepEvent, tr: TruthRep) =
    assertPathMatchesTruth(what, sc, rep.path.map { it[0] }, null, tr.iLow, tr.iTopEnd)

/** Rows at which a stretch of [run] splits at an unbridged gap (Anchors.kt `gapCuts`). */
fun gapCutRows(run: Run): List<Int> {
    val (calib, imu, _) = calibrateRun(scaleRun(run), BellProfile(), CalibrationConfig(), null)
    return gapCuts(imu, calib, staticMask(imu)).map { it.at }
}
