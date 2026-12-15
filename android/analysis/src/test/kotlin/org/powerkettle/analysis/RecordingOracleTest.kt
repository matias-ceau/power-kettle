package org.powerkettle.analysis

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

class RecordingOracleTest {
    @Test
    fun recordingsMatchPython() {
        val scenarios = Oracle.scenarios()
        assertEquals(true, scenarios.isNotEmpty())
        for (sc in scenarios) {
            val bytes = File(File(Oracle.dir, sc), "run.pkraw").readBytes()
            val log = readRawLog(bytes)
            assertContentEquals(bytes, writeRawLog(log.meta, log.records), "$sc: rewritten bytes")

            val rec = toRecording(log)
            val exp = Oracle.json(sc, "recording.json").jsonObject
            val runs = exp["runs"]!!.jsonArray
            assertEquals(runs.size, rec.runs.size, "$sc: run count")
            for ((i, er) in runs.withIndex()) {
                val e = er.jsonObject
                val r = rec.runs[i]
                val w = "$sc run $i"
                assertEquals(e["n"]!!.jsonPrimitive.int, r.n, "$w n")
                assertEquals(e["first_index"]!!.jsonPrimitive.long, r.sampleIndex[0], "$w first_index")
                Oracle.assertClose(e["rate_hz"]!!.jsonPrimitive.double, r.rateHz, "$w rate_hz")
                assertEquals(e["rate_estimated"]!!.jsonPrimitive.boolean, r.rateEstimated, "$w rate_estimated")
                assertEquals(e["acc_range_g"]!!.jsonPrimitive.int, r.accRangeG, "$w acc range")
                assertEquals(e["gyro_range_dps"]!!.jsonPrimitive.int, r.gyroRangeDps, "$w gyro range")
                val gaps = e["gaps"]!!.jsonArray.map { Pair(it.jsonArray[0].jsonPrimitive.long, it.jsonArray[1].jsonPrimitive.long) }
                assertEquals(gaps, r.gaps, "$w gaps")
                assertEquals(e["n_statuses"]!!.jsonPrimitive.int, r.statuses.size, "$w statuses")
            }
            val markers = exp["markers"]!!.jsonArray
            assertEquals(markers.size, rec.markers.size, "$sc: marker count")
            for ((i, m) in markers.withIndex()) {
                Oracle.assertClose(m.jsonArray[0].jsonPrimitive.double, rec.markers[i].first, "$sc marker $i ms")
                assertEquals(m.jsonArray[1].jsonPrimitive.content, rec.markers[i].second, "$sc marker $i text")
            }
            val events = exp["events"]!!.jsonArray
            assertEquals(events.size, rec.events.size, "$sc: event count")
            for ((i, ev) in events.withIndex()) {
                Oracle.assertClose(ev.jsonArray[0].jsonPrimitive.double, rec.events[i].first, "$sc event $i ms")
                assertEquals(ev.jsonArray[1] as JsonObject, rec.events[i].second, "$sc event $i")
            }
        }
    }
}
