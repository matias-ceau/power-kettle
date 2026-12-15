package org.powerkettle.analysis

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The stages of the Python chain (`make_oracle.write_stages`) computed by the Kotlin port. */
class Chain(
    val imu: ImuData, val q: Mat, val bias: Mat, val kin: Kinematics,
    val rawAnchors: List<Anchor>, val anchors: List<Anchor>, val v: Mat, val pos: Mat, val p: DoubleArray,
)

/** Scale, calibrate, orientation, kinematics, anchors, v / pos, `refineRests`, v / pos / power again. */
fun runChain(scenario: String): Chain {
    val rec = toRecording(readRawLog(File(File(Oracle.dir, scenario), "run.pkraw").readBytes()))
    val imu = scaleRun(rec.runs[0])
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
    return Chain(imu, o.q, o.bias, kin, raw, anchors, v, pos, power(kin.aCom, v, bell.massKg))
}

/**
 * The whole chain of `stages/` run in Kotlin from each scenario's recording (Tasks 4-10) against
 * every array under `stages/` and `stages/anchors.json` / `raw_anchors.json` (this checks `refineRests`).
 */
class IntegrateOracleTest {
    private fun anchorList(sc: String, file: String) = Oracle.json(sc, file).jsonArray.map {
        val a = it.jsonArray
        Triple(a[0].jsonPrimitive.int, a[1].jsonPrimitive.int, a[2].jsonPrimitive.content)
    }

    @Test
    fun stageChainMatchesPython() {
        val scenarios = Oracle.scenarios()
        var compared = 0
        for (sc in scenarios) {
            if ("error" in Oracle.json(sc, "calibration.json").jsonObject) continue // no_still: no stages
            val c = runChain(sc)
            Oracle.assertMatClose(Oracle.npy(sc, "stages/q.npy"), c.q, "$sc q", quaternion = true)
            Oracle.assertMatClose(Oracle.npy(sc, "stages/bias.npy"), c.bias, "$sc bias")
            Oracle.assertMatClose(Oracle.npy(sc, "stages/a_com.npy"), c.kin.aCom, "$sc a_com")
            Oracle.assertMatClose(Oracle.npy(sc, "stages/omega_w.npy"), c.kin.omegaW, "$sc omega_w")
            Oracle.assertMatClose(Oracle.npy(sc, "stages/alpha_w.npy"), c.kin.alphaW, "$sc alpha_w")
            assertEquals(anchorList(sc, "stages/raw_anchors.json"),
                c.rawAnchors.map { Triple(it.i0, it.i1, it.kind.label) }, "$sc raw anchors")
            assertEquals(anchorList(sc, "stages/anchors.json"),
                c.anchors.map { Triple(it.i0, it.i1, it.kind.label) }, "$sc anchors")
            Oracle.assertMatClose(Oracle.npy(sc, "stages/v.npy"), c.v, "$sc v")
            Oracle.assertMatClose(Oracle.npy(sc, "stages/pos.npy"), c.pos, "$sc pos")
            val pw = Oracle.npy(sc, "stages/P.npy")
            assertEquals(pw.doubles.size, c.p.size, "$sc P size")
            for (i in c.p.indices) Oracle.assertClose(pw.doubles[i], c.p[i], "$sc P[$i]")
            compared++
        }
        assertTrue("tremor_free_hold" in scenarios && "float_residual" in scenarios)
        assertEquals(scenarios.size - 1, compared, "every scenario but no_still has stages")
    }
}
