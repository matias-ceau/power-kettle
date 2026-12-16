package org.powerkettle.analysis

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.jsonObject

/**
 * `estimateOrientation(imu, calibrate(imu, bell))` on every scenario with stages against
 * `stages/q.npy` (up to sign) and `stages/bias.npy`. `gap_bridged` exercises the cubic Hermite
 * bridging, `gap_pull` an unbridged gap.
 */
class OrientationOracleTest {
    @Test
    fun orientationMatchesPython() {
        val scenarios = Oracle.scenarios()
        var compared = 0
        for (sc in scenarios) {
            if ("error" in Oracle.json(sc, "calibration.json").jsonObject) continue // no_still: no stages
            val rec = toRecording(readRawLog(File(File(Oracle.dir, sc), "run.pkraw").readBytes()))
            val imu = scaleRun(rec.runs[0])
            val res = estimateOrientation(imu, calibrate(imu, BellProfile()))
            Oracle.assertMatClose(Oracle.npy(sc, "stages/q.npy"), res.q, "$sc q", quaternion = true)
            Oracle.assertMatClose(Oracle.npy(sc, "stages/bias.npy"), res.bias, "$sc bias")
            compared++
        }
        assertTrue("gap_bridged" in scenarios && "gap_pull" in scenarios)
        assertEquals(scenarios.size - 2, compared, "every scenario but no_still and no_still_seed3 has stages")
    }
}
