package org.powerkettle.analysis

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The whole chain of `stages/` run in Kotlin from each scenario's recording (Tasks 4-10) against
 * every array under `stages/` and `stages/anchors.json` / `raw_anchors.json` (this checks `refineRests`).
 * In the scenarios of [CHANGED_BY_SPLIT] the anchors, v, pos and P are compared outside the
 * [splitRows] only: this chain has no tilt correction after a gap, so inside them neither
 * Python's θ plane nor the pieces' gives truth-like anchors (the production chain, with the
 * correction, is checked against the truth in `PipelineOracleTest`).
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
            assertEquals(sc in SPLIT_AT_GAP, c.stretches.any { it.afterGap }, "$sc: a stretch split at a gap")
            val changed = if (sc in CHANGED_BY_SPLIT) splitRows(c.stretches, c.imu.t.size) else emptyList()
            val row = outside(changed)
            assertEquals(anchorsOutside(anchorList(sc, "stages/raw_anchors.json"), changed),
                anchorsOutside(c.rawAnchors.map { Triple(it.i0, it.i1, it.kind.label) }, changed), "$sc raw anchors")
            assertEquals(anchorsOutside(anchorList(sc, "stages/anchors.json"), changed),
                anchorsOutside(c.anchors.map { Triple(it.i0, it.i1, it.kind.label) }, changed), "$sc anchors")
            Oracle.assertMatClose(Oracle.npy(sc, "stages/v.npy"), c.v, "$sc v", row = row)
            Oracle.assertMatClose(Oracle.npy(sc, "stages/pos.npy"), c.pos, "$sc pos", row = row)
            val pw = Oracle.npy(sc, "stages/P.npy")
            assertEquals(pw.doubles.size, c.p.size, "$sc P size")
            for (i in c.p.indices) if (row(i)) Oracle.assertClose(pw.doubles[i], c.p[i], "$sc P[$i]")
            compared++
        }
        assertTrue("tremor_free_hold" in scenarios && "float_residual" in scenarios)
        assertEquals(scenarios.size - 2, compared, "every scenario but no_still and no_still_seed3 has stages")
    }
}
