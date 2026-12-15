package org.powerkettle.analysis

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ImuOracleTest {
    @Test
    fun scaleRunMatchesPython() {
        val scenarios = Oracle.scenarios()
        assertTrue(scenarios.isNotEmpty())
        for (sc in scenarios) {
            val rec = toRecording(readRawLog(File(File(Oracle.dir, sc), "run.pkraw").readBytes()))
            val imu = scaleRun(rec.runs[0])
            val t = Oracle.npy(sc, "imu/t.npy")
            assertEquals(t.doubles.size, imu.t.size, "$sc: n")
            for (i in imu.t.indices) Oracle.assertClose(t.doubles[i], imu.t[i], "$sc t[$i]")
            Oracle.assertMatClose(Oracle.npy(sc, "imu/acc.npy"), imu.acc, "$sc acc")
            Oracle.assertMatClose(Oracle.npy(sc, "imu/gyro.npy"), imu.gyro, "$sc gyro")
            val valid = Oracle.npy(sc, "imu/valid.npy").doubles
            val sat = Oracle.npy(sc, "imu/saturated.npy").doubles
            assertEquals(valid.size, imu.valid.size, "$sc valid n")
            for (i in valid.indices) {
                assertEquals(valid[i] == 1.0, imu.valid[i], "$sc valid[$i]")
                assertEquals(sat[i] == 1.0, imu.saturated[i], "$sc saturated[$i]")
            }
            assertEquals(rec.runs[0].rateHz, imu.fs)
            assertEquals(rec.runs[0].sampleIndex[0], imu.firstIndex)
        }
    }
}
