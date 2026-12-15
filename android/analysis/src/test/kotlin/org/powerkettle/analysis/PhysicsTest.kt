package org.powerkettle.analysis

import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * Port of `tests/test_physics.py`: physics sanity checks of the production chain and the
 * characterisation of the zero-velocity assumption at the backswing low. The Python session
 * (8 left snatches, a 3 s hold, swings) runs on the oracle scenario `snatch_lr` (8 left and 8
 * right snatches, then a 3 s hold); the residual-speed sessions on `low_residual_015` / `_030`.
 */
class PhysicsTest {
    companion object {
        private const val SCENARIO = "snatch_lr"
        private val BELL = BellProfile()

        private class Session(val run: Run, val m: Motion, val reps: List<Rep>, val sets: List<SetResult>)

        private val session: Session by lazy {
            val run = scenarioRun(SCENARIO)
            val (calib, imu, _) = calibrateRun(scaleRun(run), BELL, CalibrationConfig(), null)
            val m = motionStages(imu, calib, BELL, AnalysisConfig())
            val res = analyseRun(run, BELL)
            Session(run, m, res.sets.flatMap { it.reps }, res.sets)
        }
    }

    /** The simulator's anchor windows of [kind]: (i0, i1) inclusive. */
    private fun windows(kind: String): List<Pair<Int, Int>> =
        Oracle.json(SCENARIO, "truth/anchor_windows.json").jsonArray.map { it.jsonArray }
            .filter { it[2].jsonPrimitive.content == kind }
            .map { it[0].jsonPrimitive.int to it[1].jsonPrimitive.int }

    /** P = m (a + g z) . v: on the floor v ~ 0, so |P| stays near 0. */
    @Test
    fun powerZeroAtRest() {
        val p = session.m.P
        val rests = windows("rest")
        assertTrue(rests.isNotEmpty())
        for ((i0, i1) in rests) {
            var mx = Double.NEGATIVE_INFINITY
            for (i in i0..i1) if (!p[i].isNaN()) mx = maxOf(mx, abs(p[i]))
            assertTrue(mx < 5.0, "($i0, $i1): $mx")
        }
    }

    /** The 3 s overhead hold (lockout window) has v ~ 0 throughout. */
    @Test
    fun velocityZeroDuringHold() {
        val holds = windows("top_lockout").filter { (i0, i1) -> i1 - i0 > 2.0 * session.run.rateHz }
        assertEquals(1, holds.size)
        val (i0, i1) = holds[0]
        val v = session.m.v
        var mx = 0.0
        for (i in i0..i1) mx = maxOf(mx, sqrt(v[i, 0] * v[i, 0] + v[i, 1] * v[i, 1] + v[i, 2] * v[i, 2]))
        assertTrue(mx < 0.05, "$mx")
    }

    /** Concentric work = m g dz + kinetic energy at the top >= m g apex, within the integration error. */
    @Test
    fun concentricWorkAtLeastLiftingWork() {
        assertTrue(session.reps.isNotEmpty())
        for ((i, r) in session.reps.withIndex()) {
            assertTrue(r.workConJ >= 0.98 * BELL.massKg * G * r.apexM, "rep $i: ${r.workConJ} vs ${r.apexM} m")
        }
    }

    /** The snatches of a set reach the same lockout height. */
    @Test
    fun lockoutHeightsConsistent() {
        assertEquals(2, session.sets.size)
        for (s in session.sets) {
            val apex = s.reps.filter { it.kind == "snatch" }.map { it.apexM }
            assertEquals(8, apex.size)
            val mean = apex.average()
            assertTrue(sqrt(apex.sumOf { (it - mean) * (it - mean) } / apex.size) < 0.05)
        }
    }

    /**
     * Characterisation: the bell still moving along the arc at the backswing low (the low anchor,
     * taken as v = 0). Kinds are unaffected and session power stays within 10 % of truth.
     */
    @ParameterizedTest
    @ValueSource(strings = ["low_residual_015", "low_residual_030"])
    fun residualSpeedAtTheLow(scenario: String) {
        val truth = truthReps(scenario)
        val res = analyseRun(scenarioRun(scenario), BELL)
        assertEquals(truth.map { it.kind }, res.sets.flatMap { it.reps }.map { it.kind })
        for ((kind, st) in res.metrics.byKind) {
            val trueAvg = truth.filter { it.kind == kind }.map { it.powerW }.average()
            assertTrue(abs(st.avg!! - trueAvg) <= 0.10 * trueAvg, "$kind: ${st.avg} vs $trueAvg")
        }
    }
}
