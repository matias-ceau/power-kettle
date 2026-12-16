package org.powerkettle.analysis

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `comAcceleration` fed the oracle's own `stages/q.npy` and `stages/bias.npy` (so this stage is
 * checked alone), with `calibrate(scaleRun(run), bell)` as `make_oracle.py` does, against
 * `stages/a_com.npy`, `omega_w.npy`, `alpha_w.npy` and `f_norm.npy`.
 */
class KinematicsOracleTest {
    @Test
    fun kinematicsMatchPython() {
        var compared = 0
        for (sc in Oracle.scenarios()) {
            if ("error" in kotlinx.serialization.json.Json.parseToJsonElement(
                    File(File(Oracle.dir, sc), "calibration.json").readText()).let { it as kotlinx.serialization.json.JsonObject }) continue
            val rec = toRecording(readRawLog(File(File(Oracle.dir, sc), "run.pkraw").readBytes()))
            val imu = scaleRun(rec.runs[0])
            val calib = calibrate(imu, BellProfile())
            val qa = Oracle.npy(sc, "stages/q.npy")
            val ba = Oracle.npy(sc, "stages/bias.npy")
            val k = comAcceleration(imu, Mat(qa.shape[0], 4, qa.doubles), calib, Mat(ba.shape[0], 3, ba.doubles))
            Oracle.assertMatClose(Oracle.npy(sc, "stages/a_com.npy"), k.aCom, "$sc a_com")
            Oracle.assertMatClose(Oracle.npy(sc, "stages/omega_w.npy"), k.omegaW, "$sc omega_w")
            Oracle.assertMatClose(Oracle.npy(sc, "stages/alpha_w.npy"), k.alphaW, "$sc alpha_w")
            val f = Oracle.npy(sc, "stages/f_norm.npy")
            assertEquals(f.doubles.size, k.fNorm.size, "$sc f_norm size")
            for (i in k.fNorm.indices) Oracle.assertClose(f.doubles[i], k.fNorm[i], "$sc f_norm[$i]")
            compared++
        }
        assertTrue(compared >= 10, "compared $compared scenarios")
    }
}
