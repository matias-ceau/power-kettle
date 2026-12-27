package org.powerkettle.analysis

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory

/**
 * The batch pipeline against the oracle, per scenario: (a) `motionStages` after `calibrateRun`
 * equals the `motion/` arrays and `motion/anchors.json` (q up to sign, the rest within the global
 * tolerance, anchors and the suspect mask exactly), and `calibrateRun`'s warnings equal
 * `calibration.json`'s; (b) `analyseRun(run, cfg = PYTHON_CONFIG).summary()` equals `result.json` (deep JSON
 * comparison, key order included, `algorithm_version` skipped; the scenarios of
 * [RESULT_CHECKED_AGAINST_TRUTH] against the simulator's truth) and each rep's path equals
 * Python's in `paths.json` (the rep with the same low), except in a set split at an unbridged gap
 * (frame per piece) and in the scenarios of [PATHS_CHECKED_AGAINST_TRUTH], whose paths are checked
 * against the truth ([assertRepPathMatchesTruth]);
 * `no_still` throws [CalibrationError] with `result.json`'s message. A stretch
 * is split at an unbridged gap in the scenarios of [SPLIT_AT_GAP] only; in those of
 * [CHANGED_BY_SPLIT] the motion arrays and anchors are compared with Python outside the
 * [splitRows], and the anchors in them with the truth.
 */
class PipelineOracleTest {
    private val withStages = Oracle.scenarios().filter { "error" !in Oracle.json(it, "calibration.json").jsonObject }

    private fun mat(sc: String, path: String, cols: Int): NpyArray = Oracle.npy(sc, "motion/$path").also {
        if (cols == 1) check(it.shape.size == 1) else check(it.shape.size == 2 && it.shape[1] == cols)
    }

    @TestFactory
    fun motionStagesMatchPython(): List<DynamicTest> = withStages.map { sc ->
        DynamicTest.dynamicTest(sc) {
            val bell = BellProfile()
            val (calib, imu, warnings) = calibrateRun(scaleRun(scenarioRun(sc)), bell, CalibrationConfig(), null)
            assertEquals(
                Oracle.json(sc, "calibration.json").jsonObject["warnings"]!!.jsonArray.map { it.jsonPrimitive.content },
                warnings, "$sc calibrateRun warnings",
            )
            val m = motionStages(imu, calib, bell, PYTHON_CONFIG)
            assertEquals(sc in SPLIT_AT_GAP, m.stretches.any { it.afterGap }, "$sc: a stretch split at a gap")
            val changed = if (sc in CHANGED_BY_SPLIT) splitRows(m.stretches, imu.t.size) else emptyList()
            val row = outside(changed)
            Oracle.assertMatClose(mat(sc, "q.npy", 4), m.q, "$sc q", quaternion = true, row = row)
            Oracle.assertMatClose(mat(sc, "bias.npy", 3), m.bias, "$sc bias", row = row)
            Oracle.assertMatClose(mat(sc, "a_com.npy", 3), m.kin.aCom, "$sc a_com", row = row)
            Oracle.assertMatClose(mat(sc, "omega_w.npy", 3), m.kin.omegaW, "$sc omega_w", row = row)
            Oracle.assertMatClose(mat(sc, "alpha_w.npy", 3), m.kin.alphaW, "$sc alpha_w", row = row)
            val fNorm = mat(sc, "f_norm.npy", 1)
            assertEquals(fNorm.doubles.size, m.kin.fNorm.size, "$sc f_norm size")
            for (i in m.kin.fNorm.indices) if (row(i)) Oracle.assertClose(fNorm.doubles[i], m.kin.fNorm[i], "$sc f_norm[$i]")
            Oracle.assertMatClose(mat(sc, "v.npy", 3), m.v, "$sc v", row = row)
            Oracle.assertMatClose(mat(sc, "pos.npy", 3), m.pos, "$sc pos", row = row)
            val p = mat(sc, "P.npy", 1)
            assertEquals(p.doubles.size, m.P.size, "$sc P size")
            for (i in m.P.indices) if (row(i)) Oracle.assertClose(p.doubles[i], m.P[i], "$sc P[$i]")
            val suspect = mat(sc, "suspect.npy", 1)
            assertEquals(suspect.doubles.map { it != 0.0 }.filterIndexed { i, _ -> row(i) },
                m.suspect.toList().filterIndexed { i, _ -> row(i) }, "$sc suspect")
            val anchors = Oracle.json(sc, "motion/anchors.json").jsonArray.map {
                val a = it.jsonArray
                Triple(a[0].jsonPrimitive.int, a[1].jsonPrimitive.int, a[2].jsonPrimitive.content)
            }
            assertEquals(anchorsOutside(anchors, changed),
                anchorsOutside(m.anchors.map { Triple(it.i0, it.i1, it.kind.label) }, changed), "$sc anchors")
            for (rows in changed) assertAnchorsMatchTruth(sc, m.anchors, rows)
        }
    }

    @TestFactory
    fun summaryAndPathsMatchPython(): List<DynamicTest> = Oracle.scenarios().map { sc ->
        DynamicTest.dynamicTest(sc) {
            val expected = Oracle.json(sc, "result.json")
            val run = scenarioRun(sc)
            if ("error" in expected.jsonObject) {
                val e = assertFailsWith<CalibrationError>(sc) { analyseRun(run, cfg = PYTHON_CONFIG) }
                assertEquals(expectedError(expected.jsonObject["error"]!!.jsonPrimitive.content), e.message, "$sc error")
                return@dynamicTest
            }
            val res = analyseRun(run, cfg = PYTHON_CONFIG)
            // algorithm 2 / 3 counts or splits what the oracle (algorithm 1) does not
            if (sc in RESULT_CHECKED_AGAINST_TRUTH) assertRepsMatchTruth(sc, res)
            else Oracle.assertJsonClose(expected, res.summary(), "$sc result")

            // paths: of a set an unbridged gap splits (its frame per piece) against the truth; of
            // every other set against Python's, rep by rep (matched by the low: a truth-checked
            // result may hold reps Python does not)
            val cuts = gapCutRows(run)
            val paths = Oracle.json(sc, "paths.json").jsonArray
            val pyLows = expected.jsonObject["reps"]!!.jsonArray.map { it.jsonObject["i_low"]!!.jsonPrimitive.int }
            assertEquals(paths.size, pyLows.size, "$sc path count")
            val truth = if (sc in SPLIT_AT_GAP || sc in PATHS_CHECKED_AGAINST_TRUTH) truthReps(sc) else emptyList()
            var compared = 0
            for (s in res.sets) {
                val split = sc in PATHS_CHECKED_AGAINST_TRUTH || cuts.any { s.iStart < it && it <= s.iEnd }
                for (r in s.reps) {
                    val got = r.path!!
                    assertEquals(3, got.cols)
                    if (split) {
                        val k = truth.indices.minBy { abs(truth[it].iLow - r.iLow) }
                        if (k != GAP_REP[sc]) assertRepPathMatchesTruth("$sc path of rep ${r.iLow}", sc, r, truth[k])
                        continue
                    }
                    val k = pyLows.indexOf(r.iLow)
                    if (k < 0) fail("$sc rep ${r.iLow}: no Python path")
                    val rows = paths[k].jsonArray
                    assertEquals(rows.size, got.rows, "$sc path $k rows")
                    for ((i, row) in rows.withIndex()) {
                        for ((j, v) in row.jsonArray.withIndex()) {
                            val e = if (v == JsonNull) Double.NaN else v.jsonPrimitive.content.toDouble()
                            Oracle.assertClose(e, got[i, j], "$sc path $k [$i, $j]")
                        }
                    }
                    compared++
                }
            }
            if (sc !in RESULT_CHECKED_AGAINST_TRUTH && cuts.isEmpty()) assertEquals(paths.size, compared, "$sc paths compared")
        }
    }

    @Test
    fun theOracleHoldsAScenarioWithoutStillWindow() {
        assertTrue(Oracle.scenarios().any { "error" in Oracle.json(it, "result.json").jsonObject })
    }
}
