package org.powerkettle.analysis

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * `detectAnchorsAndForwards` fed the oracle's own `stages/q.npy` and the kinematics from it
 * (`comAcceleration` with `stages/bias.npy`, checked by `KinematicsOracleTest`), with
 * `calibrate(scaleRun(run), bell)` as `make_oracle.py` does: the anchors equal
 * `stages/raw_anchors.json` exactly; the stretches equal `stages/stretches.json` (bounds exactly,
 * hint and forward within the global tolerance). The forwards are compared exactly, sign
 * included: a sign decided from finite cues is the same for either eigenvector sign, and an
 * undecided one follows the hint. The one case where Python's forward depends on LAPACK's
 * eigenvector sign (no qualifying θ maximum under either sign: Python takes +1, Kotlin leaves the
 * sign undecided, see `peakSign`) occurs in no scenario; `AnchorsTest.noQualifyingPeakLeavesTheSignUndecided`
 * pins it.
 *
 * A stretch split at an unbridged gap (the scenarios of [SPLIT_AT_GAP], Task 16; Python does not
 * split): its pieces together have the bounds of Python's stretch and each its hint; their
 * forwards (each piece's own axis) are not compared. In the scenarios of [CHANGED_BY_SPLIT] the
 * anchors are compared outside the [splitRows] only (see `IntegrateOracleTest`).
 */
class AnchorsOracleTest {
    private fun vec(e: kotlinx.serialization.json.JsonElement) = e.jsonArray.map { it.jsonPrimitive.double }.toDoubleArray()

    @Test
    fun anchorsAndForwardsMatchPython() {
        val scenarios = Oracle.scenarios()
        var compared = 0
        for (sc in scenarios) {
            if ("error" in Oracle.json(sc, "calibration.json").jsonObject) continue // no_still: no stages
            val rec = toRecording(readRawLog(File(File(Oracle.dir, sc), "run.pkraw").readBytes()))
            val imu = scaleRun(rec.runs[0])
            val calib = calibrate(imu, BellProfile())
            val qa = Oracle.npy(sc, "stages/q.npy")
            val ba = Oracle.npy(sc, "stages/bias.npy")
            val q = Mat(qa.shape[0], 4, qa.doubles)
            val kin = comAcceleration(imu, q, calib, Mat(ba.shape[0], 3, ba.doubles))
            val (anchors, stretches) = detectAnchorsAndForwards(imu, q, kin, calib)
            assertEquals(sc in SPLIT_AT_GAP, stretches.any { it.afterGap }, "$sc: a stretch split at a gap")
            val changed = if (sc in CHANGED_BY_SPLIT) splitRows(stretches, imu.t.size) else emptyList()

            val want = Oracle.json(sc, "stages/raw_anchors.json").jsonArray.map {
                val a = it.jsonArray
                Triple(a[0].jsonPrimitive.int, a[1].jsonPrimitive.int, a[2].jsonPrimitive.content)
            }
            assertEquals(anchorsOutside(want, changed),
                anchorsOutside(anchors.map { Triple(it.i0, it.i1, it.kind.label) }, changed), "$sc raw anchors")

            // the pieces of each stretch (one unless split at a gap)
            val groups = ArrayList<List<Stretch>>()
            for (st in stretches) if (st.afterGap) groups[groups.size - 1] = groups.last() + st else groups.add(listOf(st))
            val ws = Oracle.json(sc, "stages/stretches.json").jsonArray.map { it.jsonObject }
            assertEquals(ws.size, groups.size, "$sc stretch count")
            for ((k, w) in ws.withIndex()) {
                val pieces = groups[k]
                assertEquals(w["s0"]!!.jsonPrimitive.int to w["s1"]!!.jsonPrimitive.int, pieces.first().s0 to pieces.last().s1, "$sc stretch $k")
                val hint = vec(w["hint"]!!)
                val fwd = vec(w["forward"]!!)
                for (st in pieces) for (j in 0 until 3) Oracle.assertClose(hint[j], st.hint[j], "$sc stretch $k hint[$j]")
                if (pieces.size == 1) for (j in 0 until 3) Oracle.assertClose(fwd[j], pieces[0].forward[j], "$sc stretch $k forward[$j]")
            }
            compared++
        }
        assertTrue("anchors_main" in scenarios && "parked_yaw" in scenarios)
        assertEquals(scenarios.size - 2, compared, "every scenario but no_still and no_still_seed3 has stages")
    }
}
