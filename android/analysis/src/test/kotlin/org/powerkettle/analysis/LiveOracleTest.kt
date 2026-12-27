package org.powerkettle.analysis

import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory

/**
 * The live analyser against the oracle, per scenario: feeding the run in 19-sample packets (split
 * at gaps, `test_live.feed_all`) gives exactly the events of `live_events.json` (same order, same
 * index of the last sample fed, JSON-equal within the global tolerance), and `finish().summary()`
 * equals `live_finish.json` (or throws [CalibrationError] with its message).
 *
 * Known divergence ([LIVE_DIVERGES_AFTER]): the deliberate `peakSign` ruling (Anchors.kt). In
 * `lie_on_side`, the windows just after the bell is stood up from its side hold no θ peak under
 * either sign; Python decides +1 there and carries the raw eigenvector (the ±y stand-up axis) as
 * the sign reference, so its live snatch reps come out "other"; the port leaves the sign
 * undecided and decides it on the snatches. The events up to the divergence still match exactly,
 * `finish()` (the batch result) matches, and the port's tail is pinned ([lieOnSideTail]): the
 * set's start and end as Python's, and 4 snatch R reps, the batch's reps 6-9 (the first snatch,
 * low 9488, is lost: the window had moved past it when the sign was decided).
 *
 * The scenarios of [CHANGED_BY_SPLIT] (a stretch split at an unbridged gap, Task 16): the events
 * sent before any data after the gap arrived equal Python's; the reps sent are checked against
 * the truth ([assertLiveRepsMatchTruth], paths included) and `finish()` too
 * ([RESULT_CHECKED_AGAINST_TRUTH]). In the other scenarios of [SPLIT_AT_GAP], the rep events of a
 * set that holds the split equal Python's but for their path (frame per piece), which is checked
 * against the truth.
 */
class LiveOracleTest {
    private fun json(events: List<Pair<Long, LiveEvent>>): List<JsonElement> =
        events.map { (i, e) -> JsonArray(listOf(JsonPrimitive(i), e.toJson())) }

    /** An event [e] ([index, event]) without the event's `path`. */
    private fun noPath(e: JsonElement) =
        JsonArray(listOf(e.jsonArray[0], JsonObject(e.jsonArray[1].jsonObject.filterKeys { it != "path" })))

    /** The live set numbers whose rows (set_start t to set_end t) hold a row of [cuts]. */
    private fun splitLiveSets(events: List<LiveEvent>, cuts: List<Int>, rate: Double): Set<Int> {
        val starts = events.filterIsInstance<SetStart>().associate { it.set to it.t * rate }
        return events.filterIsInstance<SetEnd>().filter { end ->
            val a = starts.getValue(end.set)
            cuts.any { a < it && it <= end.t * rate + 0.5 }
        }.map { it.set }.toSet()
    }

    /** The events of `lie_on_side` after the divergence: Python's [want], the port's [got]. */
    private fun lieOnSideTail(want: List<JsonElement>, got: List<JsonElement>, batch: SessionResult) {
        fun ev(e: JsonElement) = e.jsonArray[1].jsonObject
        fun num(e: JsonElement, key: String) = ev(e)[key]!!.jsonPrimitive.double
        fun str(e: JsonElement, key: String) = ev(e)[key]!!.jsonPrimitive.content
        assertEquals(listOf("set_start", "rep", "rep", "rep", "rep", "set_end"), got.map { str(it, "type") })
        Oracle.assertClose(num(want.first(), "t"), num(got.first(), "t"), "lie_on_side set_start t")
        assertEquals("set_end", str(want.last(), "type"))
        assertEquals(want.last().jsonArray[0], got.last().jsonArray[0], "lie_on_side set_end index")
        assertEquals(str(want.last(), "set"), str(got.last(), "set"))
        Oracle.assertClose(num(want.last(), "t"), num(got.last(), "t"), "lie_on_side set_end t")
        val reps = batch.sets.flatMap { it.reps }
        for ((k, e) in got.subList(1, 5).withIndex()) {
            assertEquals(listOf("snatch", "R", "1", "$k"), listOf(str(e, "kind"), str(e, "hand"), str(e, "set"), str(e, "rep")))
            val batchPower = reps[6 + k].powerW
            assertTrue(abs(num(e, "power_w") - batchPower) <= 0.01 * abs(batchPower), "rep $k power ${num(e, "power_w")} vs batch $batchPower")
        }
    }

    /** The events of a tremor-free hold's scenario after its third snatch: the set goes on through the hold, as in the [batch]. */
    private fun quietHoldTail(got: List<JsonElement>, batch: SessionResult) {
        val reps = batch.sets.single().reps
        val events = got.map { it.jsonArray[1].jsonObject }
        assertEquals(List(reps.size - 3) { "rep" } + "set_end", events.map { it["type"]!!.jsonPrimitive.content })
        assertEquals(reps.drop(3).map { it.kind to it.hand }, events.dropLast(1).map { it["kind"]!!.jsonPrimitive.content to it["hand"]!!.jsonPrimitive.content })
    }

    @TestFactory
    fun liveEventsAndFinishMatchPython(): List<DynamicTest> = Oracle.scenarios().map { sc ->
        DynamicTest.dynamicTest(sc) {
            val run = scenarioRun(sc)
            val live = liveFor(run, cfg = PYTHON_CONFIG)
            val fed = feedAll(live, run).events
            val got = json(fed)
            val want = Oracle.json(sc, "live_events.json").jsonArray
            val upTo = LIVE_DIVERGES_AFTER[sc]
            if (sc in CHANGED_BY_SPLIT) { // up to the gap as Python; the reps after it against the truth
                val gapEnd = run.gaps.minOf { it.second } // the first sample after the first gap
                val before = want.count { it.jsonArray[0].jsonPrimitive.long < gapEnd }
                assertTrue(before > 0 && got.size >= before, "$sc: events before the gap")
                for (k in 0 until before) Oracle.assertJsonClose(want[k], got[k], "$sc event $k")
                assertTrue(got.size == before || got[before].jsonArray[0].jsonPrimitive.long >= gapEnd, "$sc: event $before before the gap")
                assertLiveRepsMatchTruth(sc, fed.map { it.second })
            } else if (upTo == null) {
                // a set split at an unbridged gap: its reps' frames are per piece, their paths
                // checked against the truth (as the batch's)
                val cuts = if (sc in SPLIT_AT_GAP) gapCutRows(run) else emptyList()
                val splitSets = splitLiveSets(fed.map { it.second }, cuts, run.rateHz)
                assertEquals(sc in SPLIT_AT_GAP, splitSets.isNotEmpty(), "$sc: a live set split at a gap")
                for (k in 0 until minOf(want.size, got.size)) {
                    val e = fed[k].second
                    if (e is RepEvent && e.set in splitSets) Oracle.assertJsonClose(noPath(want[k]), noPath(got[k]), "$sc event $k")
                    else Oracle.assertJsonClose(want[k], got[k], "$sc event $k")
                }
                assertEquals(want.size, got.size, "$sc event count")
                if (splitSets.isNotEmpty()) {
                    val truth = truthReps(sc)
                    val reps = fed.map { it.second }.filterIsInstance<RepEvent>()
                    assertEquals(truth.size, reps.size, "$sc live rep count")
                    for ((k, e) in reps.withIndex()) if (e.set in splitSets) assertRepPathMatchesTruth("$sc live rep $k path", sc, e, truth[k])
                }
            } else {
                for (k in 0 until upTo) Oracle.assertJsonClose(want[k], got[k], "$sc event $k")
                assertNotEquals(want.drop(upTo), got.drop(upTo), "$sc: the divergence is gone, drop it from LIVE_DIVERGES_AFTER")
                if (sc == "lie_on_side") lieOnSideTail(want.drop(upTo), got.drop(upTo), live.finish())
                else quietHoldTail(got.drop(upTo), live.finish())
            }

            val finish = Oracle.json(sc, "live_finish.json")
            if ("error" in finish.jsonObject) {
                val e = assertFailsWith<CalibrationError>(sc) { live.finish() }
                assertEquals(expectedError(finish.jsonObject["error"]!!.jsonPrimitive.content), e.message, "$sc error")
            } else if (sc in RESULT_CHECKED_AGAINST_TRUTH) {
                assertRepsMatchTruth(sc, live.finish())
            } else {
                Oracle.assertJsonClose(finish, live.finish().summary(), "$sc finish")
            }
        }
    }
}
