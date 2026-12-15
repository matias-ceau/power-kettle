package org.powerkettle.analysis

import java.io.File
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** `scaleRun` -> `calibrate` -> `correctAccScale` (the `calibrate_run` path without prior) against `calibration.json`. */
class CalibrationOracleTest {
    private fun vec(e: kotlinx.serialization.json.JsonElement) = e.jsonArray.map { it.jsonPrimitive.double }

    private fun assertVec(expected: kotlinx.serialization.json.JsonElement, actual: DoubleArray, what: String) {
        val e = vec(expected)
        assertEquals(e.size, actual.size, "$what size")
        for (i in e.indices) Oracle.assertClose(e[i], actual[i], "$what[$i]")
    }

    /** `pipeline.pre_calibration_warning`. */
    private fun preCalibrationWarning(calib: Calibration, fs: Double): List<String> {
        val s = calib.still.first / fs
        if (s <= 1.0) return emptyList()
        return listOf(String.format(Locale.ROOT, "%.1f s of data before the calibration window " +
            "(orientation integrated backwards from it)", s))
    }

    @Test
    fun calibrationMatchesPython() {
        val scenarios = Oracle.scenarios()
        assertTrue(scenarios.isNotEmpty())
        var errors = 0
        for (sc in scenarios) {
            val rec = toRecording(readRawLog(File(File(Oracle.dir, sc), "run.pkraw").readBytes()))
            val imu = scaleRun(rec.runs[0])
            val expected = Oracle.json(sc, "calibration.json").jsonObject
            if ("error" in expected) {
                errors++
                val e = try {
                    calibrate(imu, BellProfile()); fail("$sc: expected CalibrationError")
                } catch (e: CalibrationError) { e }
                assertEquals(expected["error"]!!.jsonPrimitive.content, e.message, "$sc error message")
                continue
            }
            val calib = calibrate(imu, BellProfile(), CalibrationConfig())
            assertVec(expected["gyro_bias"]!!, calib.gyroBias, "$sc gyro_bias")
            assertVec(expected["up_s"]!!, calib.upS, "$sc up_s")
            assertVec(expected["out_s"]!!, calib.outS, "$sc out_s")
            assertVec(expected["lever_arm_s"]!!, calib.leverArmS, "$sc lever_arm_s")
            val q0 = vec(expected["q0"]!!)
            val sign = if (q0.indices.all { Math.abs(q0[it] - calib.q0[it]) <= 1e-9 + 1e-6 * Math.abs(q0[it]) }) 1.0 else -1.0
            for (i in 0 until 4) Oracle.assertClose(q0[i], sign * calib.q0[i], "$sc q0[$i] (up to sign)")
            val still = expected["still"]!!.jsonArray
            assertEquals(still[0].jsonPrimitive.int until still[1].jsonPrimitive.int, calib.still, "$sc still")
            Oracle.assertClose(expected["g_measured"]!!.jsonPrimitive.double, calib.gMeasured, "$sc g_measured")

            val corrected = correctAccScale(imu, calib)
            val warnings = calib.warnings + preCalibrationWarning(calib, corrected.fs)
            assertEquals(expected["warnings"]!!.jsonArray.map { it.jsonPrimitive.content }, warnings, "$sc warnings")

            // the corrected accelerometer reads g at rest: the mean over the still window is |f| = g
            val mean = nanmean(corrected.acc, calib.still.first, calib.still.last + 1)
            Oracle.assertClose(G, Math.sqrt(mean.sumOf { it * it }), "$sc corrected |f| in the still window")
        }
        assertTrue(errors > 0, "the oracle has a no_still scenario")
    }
}
