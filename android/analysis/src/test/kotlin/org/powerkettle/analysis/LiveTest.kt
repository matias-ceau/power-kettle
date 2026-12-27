package org.powerkettle.analysis

import kotlin.math.abs
import kotlin.math.max
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

const val CHUNK = 19 // samples per BLE packet

fun liveFor(run: Run, prior: Calibration? = null, cfg: AnalysisConfig = AnalysisConfig()): LiveAnalyser = LiveAnalyser(
    BellProfile(), cfg, run.rateHz, run.accRangeG, run.gyroRangeDps,
    rateEstimated = run.rateEstimated, priorCalib = prior,
)

/** Rows [lo, hi) of [run]'s raw samples (n x 6). */
fun rawRows(run: Run, lo: Int, hi: Int): ShortArray = run.raw.copyOfRange(6 * lo, 6 * hi)

/** The events of a feed, each with the sensor index of the last sample fed when it came back, and the time spent in `feed`. */
class Fed(val events: List<Pair<Long, LiveEvent>>, val spentS: Double)

/**
 * `test_live.feed_all`: feeds [run] in packets of [chunk] consecutive samples (split at gaps).
 * [before] is called before each feed with the packet's first row.
 */
fun feedAll(live: LiveAnalyser, run: Run, chunk: Int = CHUNK, before: (Int) -> Unit = {}): Fed {
    val events = ArrayList<Pair<Long, LiveEvent>>()
    var spent = 0L
    val idx = run.sampleIndex
    var lo0 = 0
    while (lo0 < run.n) {
        var hi0 = lo0 + 1
        while (hi0 < run.n && idx[hi0] == idx[hi0 - 1] + 1) hi0++
        for (lo in lo0 until hi0 step chunk) {
            val hi = minOf(lo + chunk, hi0)
            before(lo)
            val t0 = System.nanoTime()
            val out = live.feed(idx[lo], rawRows(run, lo, hi))
            spent += System.nanoTime() - t0
            for (e in out) events.add(idx[hi - 1] to e)
        }
        lo0 = hi0
    }
    return Fed(events, spent / 1e9)
}

/**
 * Port of `tests/test_live.py`. Its simulator sessions are oracle scenarios with the same moves
 * and configuration: `live_long` its LONG (10 minutes), `live_short` its SHORT (also with seed 2
 * and an accelerometer bias), `live_swing15` the checkpoint-gap session, `live_long_hold` the
 * 60 s hold. Sessions an earlier scenario already covers use it: `no_still_seed3`,
 * `calibration_after_set`, `lockout_012`, `acc_scale_105` (accelerometer scale, the
 * SWING_SNATCH session at 1.05), `parked_yaw_*` (the parked-turned bell, test_pipeline's yaw
 * session), `reconnect` (prior calibration: the cut falls mid rep 4 as in Python) and
 * `swing_snatch` (unbridged gaps, the reps checked as in `PipelineTest`). Gaps and crops are made
 * on the recorded run ([withGap], [crop]).
 */
class LiveTest {
    companion object {
        const val MAX_LATENCY_S = 0.6
        const val MAX_RUNTIME_S = 30.0

        /** The 10-minute session, fed live, and its batch result. */
        private val long by lazy { LongSession() }
    }

    private class LongSession {
        val run = scenarioRun("live_long")
        val live = liveFor(run)
        val fed = feedAll(live, run)
        val batch = analyseRun(run)
    }

    private fun batchReps(res: SessionResult): List<Rep> = res.sets.flatMap { it.reps }

    private inline fun <reified T : LiveEvent> ofType(events: List<Pair<Long, LiveEvent>>): List<Pair<Long, T>> =
        events.mapNotNull { (i, e) -> if (e is T) i to e else null }

    /** pytest.approx: |got - want| <= max(rel |want|, abs). */
    private fun approx(want: Double, got: Double, rel: Double = 1e-6, abs: Double = 1e-12, what: String = "") {
        assertTrue(abs(got - want) <= max(rel * abs(want), abs), "$what: want $want, got $got")
    }

    // ----------------------------------------------------------------- 10-min session
    /** calibration, then per set: set_start, its reps (numbered from 0), set_end. */
    @Test
    fun eventOrder() {
        val events = long.fed.events.map { it.second }
        val cal = assertIs<CalibrationEvent>(events[0])
        assertTrue(cal.ok)
        assertTrue(events.none { it is Warning })
        var k = 0
        var i = 0
        var open = false
        for (e in events.drop(1)) {
            when (e) {
                is SetStart -> { assertTrue(!open && e.set == k); open = true; i = 0 }
                is RepEvent -> { assertTrue(open); assertEquals(k to i, e.set to e.rep); i++ }
                is SetEnd -> { assertTrue(open && e.set == k); open = false; k++ }
                else -> throw AssertionError("unexpected $e")
            }
        }
        assertTrue(!open)
        assertEquals(long.batch.sets.size, k)
    }

    @Test
    fun repsMatchBatch() {
        val reps = ofType<RepEvent>(long.fed.events).map { it.second }
        val ref = batchReps(long.batch)
        assertEquals(153, ref.size)
        assertEquals(ref.size, reps.size)
        assertEquals(ref.map { it.kind }, reps.map { it.kind })
        assertEquals(ref.map { it.hand }, reps.map { it.hand })
        for ((j, p) in reps.zip(ref).withIndex()) {
            val (e, r) = p
            approx(r.powerW, e.powerW, rel = 0.01, what = "power $j")
            approx(r.peakPowerW, e.peakPowerW, rel = 0.01, what = "peak power $j")
            approx(r.peakVelocityMs, e.peakVelocityMs, rel = 0.01, what = "peak velocity $j")
            approx(r.apexM, e.apexM, rel = 0.01, what = "apex $j")
        }
    }

    @Test
    fun setStartsAndEndsMatchBatch() {
        val starts = ofType<SetStart>(long.fed.events).map { it.second }
        val ends = ofType<SetEnd>(long.fed.events).map { it.second }
        val batch = long.batch
        assertEquals(batch.sets.size, starts.size)
        for ((e, s) in starts.zip(batch.sets)) approx(s.tStart, e.t, rel = 0.0, abs = 1e-9, what = "set start")
        assertEquals(batch.sets.size, ends.size)
        for ((e, m) in ends.zip(batch.setMetrics)) {
            assertEquals(m.repsByKindHand, e.metrics.repsByKindHand)
            assertEquals(m.qualifying, e.metrics.qualifying)
            for ((kind, st) in m.byKind) {
                val got = e.metrics.byKind.getValue(kind)
                assertEquals(st.n, got.n)
                approx(st.avg!!, got.avg!!, rel = 0.01, what = "avg $kind")
            }
            approx(m.paceRpm!!, e.metrics.paceRpm!!, rel = 0.01, what = "pace")
        }
    }

    /** Each rep is reported at most 0.6 s (simulated time) after its true top. */
    @Test
    fun repLatency() {
        val reps = ofType<RepEvent>(long.fed.events)
        val truth = truthReps("live_long")
        assertEquals(truth.size, reps.size)
        val first = long.run.sampleIndex[0]
        val late = reps.zip(truth).map { (e, tr) -> (e.first - first - tr.iTop) / 400.0 } // truth t = k / fs_true
        assertTrue(late.max() <= MAX_LATENCY_S, "${late.max()}")
        assertTrue(late.min() > 0.0)
    }

    @Test
    fun runtimeOfTenMinutes() {
        assertTrue(long.run.n / 400.0 > 600.0)
        assertTrue(long.fed.spentS < MAX_RUNTIME_S, "${long.fed.spentS} s")
        println("live_long: ${long.run.n} samples fed in ${"%.2f".format(long.fed.spentS)} s")
    }

    private fun assertJsonSafe(e: JsonElement, what: String) {
        when (e) {
            is JsonObject -> for ((k, v) in e) assertJsonSafe(v, "$what.$k")
            is JsonArray -> for ((i, v) in e.withIndex()) assertJsonSafe(v, "$what[$i]")
            is JsonPrimitive -> if (e !is JsonNull && !e.isString) {
                assertTrue(e.content !in setOf("NaN", "Infinity", "-Infinity"), "$what: ${e.content}")
            }
        }
    }

    @Test
    fun eventsJsonSafeWithSideViewPath() {
        val evs = JsonArray(long.fed.events.map { it.second.toJson() })
        assertJsonSafe(evs, "events")
        assertEquals(evs, Json.parseToJsonElement(Json.encodeToString(JsonElement.serializer(), evs)))
        val rep = long.fed.events.map { it.second }.filterIsInstance<RepEvent>().first()
        val json = rep.toJson()
        assertTrue(json.keys.containsAll(listOf("type", "set", "rep", "kind", "hand", "power_w", "peak_power_w",
            "peak_velocity_ms", "apex_m", "path")))
        val path = rep.path
        assertTrue(path.all { it.size == 2 } && path.size > 10)
        assertEquals(0.0, abs(path[0][0]) + abs(path[0][1]))
        for (p in path) for (x in p) if (!x.isNaN()) assertEquals(Math.rint(x * 1000.0) / 1000.0, x)
        val zMax = path.filter { !it[1].isNaN() }.maxOf { it[1] }
        approx(rep.apexM, zMax, rel = 0.0, abs = 0.01, what = "z is up")
    }

    @Test
    fun finishIsTheBatchResult() {
        assertEquals(long.batch.summary(), long.live.finish().summary())
    }

    // ----------------------------------------------------------------- memory
    /**
     * The scaled rows are kept from the window start on only (less the rows `clean` reads before
     * it), the raw rows all, and buffers grow in bounded steps: over the 10-minute session the
     * scaled buffers follow the longest window (a floor rest: the window spans it), never the
     * session, and finish() is still the batch.
     */
    @Test
    fun scaledBuffersStayBounded() {
        val run = long.run
        val live = liveFor(run)
        var most = 0
        var window = 0
        feedAll(live, run) { most = max(most, live.scaledCapacity); window = max(window, live.windowRows) }
        most = max(most, live.scaledCapacity)
        println("live_long: ${run.n} rows, scaled buffers at most $most rows, longest window $window rows")
        assertTrue(live.scaledFrom in 1..live.windowStart, "scaled rows kept from ${live.scaledFrom}, window from ${live.windowStart}")
        // half as much again as the rows in use: the window, the rows of a tick, clean's margin
        assertTrue(most <= max(4096, 3 * (window + 400) / 2), "scaled buffers held $most rows, longest window $window rows")
        assertTrue(most < run.n / 5, "scaled buffers held $most of ${run.n} rows")
        assertTrue(live.rawCapacity >= run.n && live.rawCapacity - run.n <= 1 shl 16, "raw buffer ${live.rawCapacity} rows")
        assertEquals(long.batch.summary(), live.finish().summary())
    }

    /**
     * Tiny buffers (rows dropped and buffers grown every few packets) give the same events and the
     * same finish() as the default ones, in every oracle scenario (gaps, reconnects, calibration
     * late or failed).
     */
    @Test
    fun bufferSizeChangesNothing() {
        for (sc in Oracle.scenarios()) {
            val run = scenarioRun(sc)
            val small = liveFor(run).also { it.initialRows = 32 }
            val ref = liveFor(run)
            assertEquals(feedAll(ref, run).events.map { it.first to it.second.toJson() },
                feedAll(small, run).events.map { it.first to it.second.toJson() }, "$sc events")
            val want = runCatching { ref.finish().summary() }
            val got = runCatching { small.finish().summary() }
            assertEquals(want.getOrNull(), got.getOrNull(), "$sc finish")
            assertEquals(want.exceptionOrNull()?.message, got.exceptionOrNull()?.message, "$sc finish error")
        }
    }

    /**
     * A lockout candidate's height computed on its own segment (low -> top) is the whole window's
     * integration's, bit for bit, wherever the window takes that path: every oracle scenario fed
     * live, and the bench clip with a 20 s hand-held hang after a low.
     */
    @Test
    fun lockoutHeightOnItsSegmentIsTheWindowsHeight() {
        var checked = 0
        val clip = scenarioRun("mixed_demo")
        val hold = scenarioRun("live_long_hold")
        val runs = Oracle.scenarios().map { it to scenarioRun(it) } + ("hang" to hangRun(clip, hold, 20.0))
        for ((sc, run) in runs) {
            val live = liveFor(run)
            live.heightCheck = { fast, full ->
                assertEquals(full.toRawBits(), fast.toRawBits(), "$sc: height $fast, window's $full")
                checked++
            }
            feedAll(live, run)
        }
        assertTrue(checked > 100, "$checked heights")
    }

    /** finish() ends the feeding (its buffers are released); it can be called again. */
    @Test
    fun finishEndsTheFeeding() {
        val run = scenarioRun("live_short")
        val live = liveFor(run)
        feedAll(live, run)
        val first = live.finish().summary()
        assertEquals(first, live.finish().summary())
        assertFailsWith<IllegalStateException> { live.feed(run.sampleIndex[run.n - 1] + 1, rawRows(run, 0, 1)) }
    }

    // ----------------------------------------------------------------- edge cases
    @Test
    fun gapReportedAndRepsStillMatch() {
        val clean = scenarioRun("live_short_seed2")
        val truth = truthReps("live_short_seed2")
        val tr = truth[2]
        val run = withGap(clean, (tr.iLow + tr.iTop) / 2, 40)
        val live = liveFor(run)
        val events = feedAll(live, run).events
        val warns = ofType<Warning>(events).map { it.second }
        assertEquals(1, warns.size)
        assertContains(warns[0].message, "gap")
        val batch = analyseRun(run)
        val reps = ofType<RepEvent>(events).map { it.second }
        val ref = batchReps(batch)
        assertEquals(truth.size, reps.size)
        assertEquals(ref.map { it.kind }, reps.map { it.kind }) // the gap rep: other (apex NaN)
        assertTrue("gap" in reps[2].flags && reps[2].powerW.isNaN())
        assertEquals(JsonNull, reps[2].toJson()["power_w"])
        for ((j, p) in reps.zip(ref).withIndex()) if (j != 2) approx(p.second.powerW, p.first.powerW, rel = 0.01, what = "power $j")
        assertEquals(batch.summary(), live.finish().summary())
    }

    /**
     * A 60-sample gap centred on a sample that is a window start (checkpoint) of the clean run,
     * mid-set: the window must not start in or next to the gap (orientation would freeze there and
     * the error carry over), so heights and paths stay those of the batch result. (Python names
     * the checkpoint, 3619; here it is read from the clean run's feed: the first window start
     * after rep 7's low.)
     */
    @Test
    fun gapOnACheckpointKeepsOrientation() {
        val clean = scenarioRun("live_swing15")
        val truth = truthReps("live_swing15")
        val starts = sortedSetOf<Int>()
        val probe = liveFor(clean)
        feedAll(probe, clean) { starts.add(probe.windowStart) }
        val checkpoint = starts.first { it > truth[7].iLow }
        assertTrue(checkpoint < truth[12].iLow, "checkpoint $checkpoint mid-set")
        val run = withGap(clean, checkpoint - 30, 60)
        val events = feedAll(liveFor(run), run).events
        val batch = analyseRun(run)
        val reps = ofType<RepEvent>(events).map { it.second }
        val ref = batchReps(batch)
        assertEquals(15, ref.size)
        assertEquals(15, reps.size)
        for ((j, p) in reps.zip(ref).withIndex()) {
            val (e, r) = p
            if (!r.apexM.isFinite()) {
                assertTrue(e.apexM.isNaN(), "$j")
                continue
            }
            approx(r.apexM, e.apexM, rel = 0.0, abs = 0.02, what = "apex $j")
            val path = r.path!!
            for ((k, row) in e.path.withIndex()) {
                for ((c, col) in intArrayOf(0, 2).withIndex()) {
                    val want = path[k, col]
                    val got = row[c]
                    if (want.isNaN() || got.isNaN()) assertTrue(want.isNaN() && got.isNaN(), "path $j [$k]")
                    else assertTrue(abs(got - want) <= 0.03 + 1e-5 * abs(want), "path $j [$k, $col]: $want vs $got")
                }
            }
        }
    }

    /**
     * A 60 s overhead hold (tremor, never a rest): the processed window stays bounded and the reps
     * still match the batch result.
     */
    @Test
    fun longHoldWindowBounded() {
        val run = scenarioRun("live_long_hold")
        val live = liveFor(run)
        var longest = 0
        val fed = feedAll(live, run) { longest = max(longest, live.windowRows) } // a tick's window in this feed, less it
        val afterRest = 5 * run.rateHz // the window may hold the first rest until its end
        assertTrue(longest <= max((MAX_WINDOW_S + CONTEXT_S) * run.rateHz, afterRest), "longest window $longest")
        assertTrue(fed.spentS < 10.0, "${fed.spentS} s")
        val batch = analyseRun(run)
        val reps = ofType<RepEvent>(fed.events).map { it.second }
        val ref = batchReps(batch)
        assertEquals(ref.map { it.kind }, reps.map { it.kind })
        assertEquals(6, reps.count { it.kind == "snatch" })
        for ((j, p) in reps.zip(ref).withIndex()) {
            val (e, r) = p
            // The window cut inside the hold re-estimates the gyro bias from part of it (~0.01°
            // of orientation after it). The "other" rep (the floor touch between the two sets)
            // has its low on a θ plateau this moves by 2 samples: 6 W. Snatch reps stay within 1 %.
            approx(r.powerW, e.powerW, rel = 0.01, abs = if (r.kind == "snatch") 1e-12 else 10.0, what = "power $j")
            approx(r.apexM, e.apexM, rel = 0.0, abs = 0.02, what = "apex $j")
        }
        assertEquals(batch.summary(), live.finish().summary())
    }

    /**
     * An 8 s overhead hold without tremor reads as a rest. Once the low before it has left the
     * window nothing there says how high the bell is: the set must go on all the same.
     */
    @Test
    fun quietHoldDoesNotEndTheSet() {
        val run = scenarioRun("live_quiet_hold")
        val batch = analyseRun(run)
        val events = feedAll(liveFor(run), run).events
        assertEquals(batch.sets.size, ofType<SetStart>(events).size)
        assertEquals(batch.sets.map { it.reps.size }, ofType<SetEnd>(events).map { it.second.metrics.repsByKindHand.values.sum() })
        assertEquals(batchReps(batch).map { it.kind }, ofType<RepEvent>(events).map { it.second.kind })
    }

    @Test
    fun noStillWindowWaitsThenFinishRaises() {
        val run = scenarioRun("no_still_seed3")
        val live = liveFor(run)
        assertEquals(emptyList(), feedAll(live, run).events)
        assertFailsWith<CalibrationError> { live.finish() }
    }

    /**
     * A still window with |f| far off g (wrong accelerometer range): one calibration event with
     * ok false and the reason, then nothing more.
     */
    @Test
    fun calibrationFailureReportedOnce() {
        val run = scenarioRun("live_short")
        val live = LiveAnalyser(BellProfile(), AnalysisConfig(), run.rateHz, 8, run.gyroRangeDps)
        val events = feedAll(live, run).events.map { it.second }
        assertEquals(1, events.size)
        val cal = assertIs<CalibrationEvent>(events[0])
        assertTrue(!cal.ok)
        assertContains(cal.warnings[0], "off g")
    }

    @Test
    fun calibrationEventCarriesWarnings() {
        val run = scenarioRun("live_short_acc_bias")
        val cal = assertIs<CalibrationEvent>(feedAll(liveFor(run), run).events[0].second)
        assertTrue(cal.ok)
        assertTrue(cal.warnings.any { "accelerometer magnitude" in it }, "${cal.warnings}")
    }

    /** A sample index going back by more than the firmware ring (1600 samples) is a new run. */
    @Test
    fun indexResetRejected() {
        val run = scenarioRun("swings")
        val live = liveFor(run)
        live.feed(2000, rawRows(run, 0, CHUNK))
        live.feed(2000L + CHUNK, rawRows(run, CHUNK, 2 * CHUNK))
        val e = assertFailsWith<IllegalArgumentException> { live.feed(2000L + CHUNK - 1601, rawRows(run, 0, CHUNK)) }
        assertContains(e.message!!, "backwards")
    }

    /** startsNewRun says, before feeding, whether feed would reject the index as a new run. */
    @Test
    fun startsNewRunPredictsTheBackwardsRejection() {
        val run = scenarioRun("swings")
        val live = liveFor(run)
        assertFalse(live.startsNewRun(0)) // nothing fed yet: any index starts this run
        live.feed(2000, rawRows(run, 0, CHUNK))
        live.feed(2000L + CHUNK, rawRows(run, CHUNK, 2 * CHUNK))
        val last = 2000L + CHUNK
        assertFalse(live.startsNewRun(last + CHUNK)) // the next packet
        assertFalse(live.startsNewRun(last)) // a retransmit
        assertFalse(live.startsNewRun(last - RING_TOLERANCE_SAMPLES)) // within the ring: accepted
        assertTrue(live.startsNewRun(last - RING_TOLERANCE_SAMPLES - 1))
        assertTrue(live.startsNewRun(0))
        assertFailsWith<IllegalArgumentException> { live.feed(last - RING_TOLERANCE_SAMPLES - 1, rawRows(run, 0, CHUNK)) }
        assertEquals(emptyList(), live.feed(last - RING_TOLERANCE_SAMPLES, rawRows(run, 0, CHUNK))) // rows already received
    }

    /** A sample index too far ahead for a run's buffers (a corrupt index) is rejected, and the run goes on. */
    @Test
    fun farAheadIndexRejected() {
        val run = scenarioRun("swings")
        val live = liveFor(run)
        live.feed(0, rawRows(run, 0, CHUNK))
        val e = assertFailsWith<IllegalArgumentException> { live.feed(Int.MAX_VALUE.toLong() * 4, rawRows(run, CHUNK, 2 * CHUNK)) }
        assertContains(e.message!!, "corrupt index")
        assertEquals(emptyList(), live.feed(CHUNK.toLong(), rawRows(run, CHUNK, 2 * CHUNK)))
        assertEquals(2 * CHUNK, live.windowRows)
    }

    /**
     * `pairwiseSum` is numpy's `np.sum` bit for bit (sequential summation differs from length 8 on).
     * Expected values: `np.sum(np.array([((i*7919)%1013-506)/(37.0*(1+i%5)) for i in range(n)]))`.
     */
    @Test
    fun pairwiseSumMatchesNumpy() {
        val want = mapOf(
            1 to -13.675675675675675, 7 to -15.430630630630631, 8 to -13.4036036036036, 9 to -13.13333333333333,
            127 to -0.7301801801801782, 128 to 2.071621621621624, 129 to 2.9229729729729774,
            1000 to 33.97612612612612, 4097 to 40.81846846846845,
        )
        for ((n, sum) in want) {
            val x = DoubleArray(n) { i -> ((i.toLong() * 7919 % 1013) - 506) / (37.0 * (1 + i % 5)) }
            assertEquals(sum, pairwiseSum(x), "n = $n")
        }
    }

    /**
     * A packet sent twice, or overlapping the samples already received (a BLE retransmit): the
     * rows already seen are dropped, the new ones kept; the result is the batch one.
     */
    @Test
    fun duplicateAndOverlappingPacketsDropped() {
        val run = scenarioRun("live_short")
        val live = liveFor(run)
        val idx = run.sampleIndex
        val events = ArrayList<LiveEvent>()
        var fed = 0
        for (lo in 0 until run.n step CHUNK) {
            val hi = minOf(lo + CHUNK, run.n)
            events += live.feed(idx[lo], rawRows(run, lo, hi))
            if (lo % (10 * CHUNK) == 0) {
                assertEquals(emptyList(), live.feed(idx[lo], rawRows(run, lo, hi))) // duplicate: nothing new
                val back = max(0, lo - 7) // overlapping: 7 old rows, then the next packet's start
                val end = minOf(hi + 5, run.n)
                events += live.feed(idx[back], rawRows(run, back, end))
                fed = hi + 5
            } else {
                fed = hi
            }
        }
        assertTrue(fed >= run.n)
        assertTrue(events.none { it is Warning })
        val batch = analyseRun(run)
        assertEquals(batchReps(batch).map { it.kind }, events.filterIsInstance<RepEvent>().map { it.kind })
        assertEquals(batch.summary(), live.finish().summary())
    }

    /**
     * Review Focus 3: every 10th packet sent twice and one packet overlapping the previous one by
     * 7 samples give the same events (at the same last index fed) and the same `finish()` as the
     * clean feed: received rows are dropped, never doubled.
     */
    @Test
    fun overlappingPacketsAreNotDoubled() {
        val run = scenarioRun("live_short")
        val cleanLive = liveFor(run)
        val clean = feedAll(cleanLive, run).events.map { it.first to it.second.toJson() }
        val live = liveFor(run)
        val idx = run.sampleIndex
        val got = ArrayList<Pair<Long, JsonObject>>()
        val overlapAt = 37 * CHUNK
        for ((k, lo) in (0 until run.n step CHUNK).withIndex()) {
            val hi = minOf(lo + CHUNK, run.n)
            val from = if (lo == overlapAt) lo - 7 else lo
            for (e in live.feed(idx[from], rawRows(run, from, hi))) got.add(idx[hi - 1] to e.toJson())
            if (k % 10 == 0) assertEquals(emptyList(), live.feed(idx[lo], rawRows(run, lo, hi)))
        }
        assertEquals(clean, got)
        assertEquals(cleanLive.finish().summary(), live.finish().summary())
    }

    /** Feeds [run]: the live reps match the batch reps (kind, hand, power) and truth's kinds. */
    private fun liveMatchesBatch(run: Run, truth: List<TruthRep>, powerRel: Double = 0.01): Pair<List<Pair<Long, LiveEvent>>, SessionResult> {
        val events = feedAll(liveFor(run), run).events
        val batch = analyseRun(run)
        val reps = ofType<RepEvent>(events).map { it.second }
        val ref = batchReps(batch)
        assertEquals(truth.map { it.kind to it.hand }, ref.map { it.kind to it.hand })
        assertEquals(ref.map { it.kind to it.hand }, reps.map { it.kind to it.hand })
        for ((j, p) in reps.zip(ref).withIndex()) approx(p.second.powerW, p.first.powerW, rel = powerRel, what = "power $j")
        return events to batch
    }

    @Test
    fun accelerometerScaleCorrectedLive() {
        liveMatchesBatch(scenarioRun("acc_scale_105"), truthReps("acc_scale_105"))
    }

    /**
     * The θ plane comes from the motion per stretch (`motionForward`) live as in the batch: the
     * sums before a checkpoint are carried, so the reps match the batch result.
     */
    @ParameterizedTest
    @ValueSource(strings = ["parked_yaw_120_120_120", "parked_yaw_180_0_0", "parked_yaw_0_120_0", "parked_yaw_85_85_85", "parked_yaw_0_85_0"])
    fun bellParkedTurnedLive(scenario: String) {
        liveMatchesBatch(scenarioRun(scenario), truthReps(scenario))
    }

    /**
     * The recording starts moving: the reps before the first still window are reported once it is
     * found (orientation integrated backwards from it), matching the batch result; the calibration
     * event carries the warning.
     */
    @Test
    fun repsBeforeCalibrationWindowLive() {
        val (events, _) = liveMatchesBatch(scenarioRun("calibration_after_set"), truthReps("calibration_after_set"))
        val cal = assertIs<CalibrationEvent>(events[0].second)
        assertTrue(cal.ok)
        assertTrue(cal.warnings.any { "before the calibration window" in it }, "${cal.warnings}")
        assertEquals(12, ofType<RepEvent>(events).size)
    }

    /** A reconnect with the previous run's calibration: live and finish use its mounting. */
    @Test
    fun priorCalibrationMountingLive() {
        val run = scenarioRun("reconnect")
        val truth = truthReps("reconnect")
        val prior = analyseRun(run).calib
        val tr = truth[4]
        val (run2, truth2) = crop(run, truth, (tr.iLow + tr.iTop) / 2)
        val live = liveFor(run2, prior)
        val events = feedAll(live, run2).events
        val batch = analyseRun(run2, priorCalib = prior)
        val reps = ofType<RepEvent>(events).map { it.second }
        val ref = batchReps(batch)
        assertEquals(truth2.map { it.kind }, ref.map { it.kind })
        assertEquals(ref.map { it.kind }, reps.map { it.kind })
        for ((j, p) in reps.zip(ref).withIndex()) approx(p.second.powerW, p.first.powerW, rel = 0.01, what = "power $j")
        val fin = live.finish()
        assertTrue(fin.calib.upS.contentEquals(prior.upS))
        assertEquals(batch.summary(), fin.summary())
    }

    private val gapSim by lazy { scenarioRun("swing_snatch") }
    private val gapTruth by lazy { truthReps("swing_snatch") }

    /**
     * A 0.5 s gap mid-swing (too long to bridge): the window holding it corrects the tilt after it
     * as the batch does, so the later reps keep their kind live too.
     */
    @Test
    fun unbridgedGapCorrectedLive() {
        val tr = gapTruth[3]
        val run = withGap(gapSim, (tr.iLow + tr.iTop) / 2, 200)
        val events = feedAll(liveFor(run), run).events
        val batch = analyseRun(run)
        val reps = ofType<RepEvent>(events).map { it.second }
        val ref = batchReps(batch)
        assertEquals(gapTruth.mapIndexed { i, t -> if (i != 3) t.kind else "other" }, ref.map { it.kind })
        assertEquals(ref.map { it.kind }, reps.map { it.kind })
        assertEquals(ref.map { it.flags.sorted() }, reps.map { it.flags.sorted() })
        for ((j, p) in reps.zip(ref).withIndex()) {
            val (e, r) = p
            if ("gap" in r.flags) continue
            approx(r.powerW, e.powerW, rel = 0.01, what = "power $j")
            approx(r.apexM, e.apexM, rel = 0.0, abs = 0.02, what = "apex $j")
        }
    }

    /**
     * No tilt correction (forced, Python's monkeypatched GAP_TILT_MAX_ITER = 0): live flags the
     * same reps "orientation" as the batch, emitting them once the next static window closes the
     * region (the gap rep's live flags cover only [low, top], before the region).
     */
    @Test
    fun unbridgedGapWithoutCorrectionFlagsLive() {
        val tr = gapTruth[4]
        val run = withGap(gapSim, (tr.iLow + tr.iTop) / 2, 200)
        val live = liveFor(run)
        live.gapTiltMaxIter = 0
        val events = feedAll(live, run).events
        val bell = BellProfile()
        val cfg = AnalysisConfig()
        val (calib, imu, warnings) = calibrateRun(scaleRun(run), bell, cfg.calibration, null)
        val m = motionStagesWith(imu, calib, bell, cfg, null, null, false, gapTiltMaxIter = 0)
        val ref = batchReps(sessionResult(imu, calib, m, warnings, cfg, null, BellProfile()))
        val reps = ofType<RepEvent>(events).map { it.second }
        assertEquals((4 until 12).toList(), ref.indices.filter { "orientation" in ref[it].flags })
        assertEquals(ref.map { it.kind }, reps.map { it.kind })
        assertEquals(
            ref.filter { "gap" !in it.flags }.map { it.flags.sorted() },
            reps.filter { "gap" !in it.flags }.map { it.flags.sorted() },
        )
    }

    /** 0.12 s lockouts: live confirms each once it has ended, as a snatch like the batch. */
    @Test
    fun shortLockoutLive() {
        liveMatchesBatch(scenarioRun("lockout_012"), truthReps("lockout_012"))
    }

    @Test
    fun constants() {
        assertEquals(0.25, PROCESS_EVERY_S)
        assertEquals(2.0, CONTEXT_S)
        assertEquals(6.0, MAX_WINDOW_S)
        assertEquals(0.5, DESCENT_MIN_MS)
        assertEquals(0.15, LOCKOUT_CONFIRM_S)
    }
}
