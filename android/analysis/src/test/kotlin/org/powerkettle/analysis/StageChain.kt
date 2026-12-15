package org.powerkettle.analysis

import java.io.File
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
