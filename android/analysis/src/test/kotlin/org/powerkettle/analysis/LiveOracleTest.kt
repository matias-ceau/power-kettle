package org.powerkettle.analysis

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory

/**
 * The live analyser against the oracle, per scenario: feeding the run in 19-sample packets (split
 * at gaps, `test_live.feed_all`) gives exactly the events of `live_events.json` (same order, same
 * index of the last sample fed, JSON-equal within the global tolerance), and `finish().summary()`
 * equals `live_finish.json` (or throws [CalibrationError] with its message).
 *
 * Known divergence ([DIVERGES_AFTER]): the deliberate `peakSign` ruling (Anchors.kt). In
 * `lie_on_side`, the windows just after the bell is stood up from its side hold no θ peak under
 * either sign; Python decides +1 there and carries the raw eigenvector (the ±y stand-up axis) as
 * the sign reference, so its live snatch reps come out "other"; the port leaves the sign
 * undecided and decides it on the snatches. The events up to the divergence still match exactly,
 * the later ones do not, and `finish()` (the batch result) matches.
 */
class LiveOracleTest {
    companion object {
        /** Scenario -> number of leading events that match Python's (the rest diverge by the ruling). */
        val DIVERGES_AFTER = mapOf("lie_on_side" to 8)
    }

    private fun events(run: Run, live: LiveAnalyser): List<JsonElement> =
        feedAll(live, run).events.map { (i, e) -> JsonArray(listOf(JsonPrimitive(i), e.toJson())) }

    @TestFactory
    fun liveEventsAndFinishMatchPython(): List<DynamicTest> = Oracle.scenarios().map { sc ->
        DynamicTest.dynamicTest(sc) {
            val run = scenarioRun(sc)
            val live = liveFor(run)
            val got = events(run, live)
            val want = Oracle.json(sc, "live_events.json").jsonArray
            val upTo = DIVERGES_AFTER[sc]
            if (upTo == null) {
                for (k in 0 until minOf(want.size, got.size)) Oracle.assertJsonClose(want[k], got[k], "$sc event $k")
                assertEquals(want.size, got.size, "$sc event count")
            } else {
                for (k in 0 until upTo) Oracle.assertJsonClose(want[k], got[k], "$sc event $k")
                assertNotEquals(want.drop(upTo), got.drop(upTo), "$sc: the divergence is gone, drop it from DIVERGES_AFTER")
            }

            val finish = Oracle.json(sc, "live_finish.json")
            if ("error" in finish.jsonObject) {
                val e = assertFailsWith<CalibrationError>(sc) { live.finish() }
                assertEquals(finish.jsonObject["error"]!!.jsonPrimitive.content, e.message, "$sc error")
            } else {
                Oracle.assertJsonClose(finish, live.finish().summary(), "$sc finish")
            }
        }
    }
}
