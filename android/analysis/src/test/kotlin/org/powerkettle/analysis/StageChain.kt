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
    val (raw, _) = detectAnchorsAndForwards(imu, o.q, kin, calib, cfg)
    val v0 = segmentVelocity(kin.aCom, imu.t, raw)
    val pos0 = segmentPosition(v0, imu.t, raw)
    val anchors = refineRests(raw, pos0, cfg)
    val v = segmentVelocity(kin.aCom, imu.t, anchors)
    val pos = segmentPosition(v, imu.t, anchors)
    return Chain(imu, calib, o.q, o.bias, kin, raw, anchors, v, pos, power(kin.aCom, v, bell.massKg))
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
