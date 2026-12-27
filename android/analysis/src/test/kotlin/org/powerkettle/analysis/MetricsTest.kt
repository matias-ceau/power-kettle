package org.powerkettle.analysis

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Port of `tests/test_metrics.py` (hand-built reps; the Python file uses no simulator). */
class MetricsTest {
    private val ref = listOf(300.0, 320.0, 310.0, 250.0, 240.0, 230.0)

    private fun approx(want: Double, got: Double?, tol: Double = 1e-6, what: String = "") {
        assertTrue(got != null && abs(want - got) <= 1e-9 + tol * abs(want), "$what: want $want, got $got")
    }

    private fun makeRep(
        power: Double = 300.0, work: Double = 400.0, kind: String = "snatch", hand: String = "L",
        flags: Set<String> = emptySet(),
    ) = Rep(
        iLow = 0, iTop = 1, iTopEnd = 1, iEnd = 2, kind = kind, hand = hand, confidence = 1.0,
        features = emptyMap(), flags = flags.toMutableSet(), powerW = power, peakPowerW = power * 1.5,
        peakVelocityMs = 2.0, workConJ = work, workEccJ = -work / 2, apexM = 0.5,
        conDurationS = 0.4, cycleS = 1.0,
    )

    private fun makeSet(reps: List<Rep>, tStart: Double = 0.0, tEnd: Double = 10.0, restBeforeS: Double = 0.0) =
        SetResult(reps, 0, 0, tStart, tEnd, restBeforeS)

    private fun setOfSnatches(powers: List<Double>, hand: String = "L", durationS: Double = 10.0) =
        makeSet(powers.map { makeRep(it, hand = hand) }, 0.0, durationS)

    private fun makeSets(restS: Double): Pair<List<SetResult>, Double> {
        val sets = listOf(
            makeSet(List(5) { makeRep() }, 0.0, 10.0),
            makeSet(List(5) { makeRep() }, 10.0 + restS, 20.0 + restS, restS),
        )
        return sets to 20.0 + restS
    }

    @Test
    fun powerStatsReference() {
        val s = powerStats(ref)
        assertEquals(275.0, s.avg)
        assertEquals(320.0, s.best)
        assertEquals(6, s.n)
        approx(310.0, s.top3)
        approx(0.25, s.dropoff)
        approx(0.13068, s.cv, 1e-4)
    }

    @Test
    fun bestEffortsReference() {
        val b = bestEfforts(ref)
        assertEquals(setOf(1, 3, 5), b.keys)
        approx(320.0, b[1]); approx(310.0, b[3]); approx(284.0, b[5])
    }

    @Test
    fun bestEffortsOmitsLongWindowsAndHandlesEmpty() {
        assertEquals(emptyMap(), bestEfforts(emptyList()))
        val b = bestEfforts(listOf(200.0, 100.0), listOf(1, 2, 3))
        assertEquals(setOf(1, 2), b.keys)
        approx(200.0, b[1]); approx(150.0, b[2])
    }

    @Test
    fun smallSessionsDoNotRaise() {
        assertEquals(PowerStats(0, null, null, null, null, null), powerStats(emptyList()))
        val one = powerStats(listOf(200.0))
        assertEquals(200.0, one.top3); assertEquals(0.0, one.dropoff); assertNull(one.cv)
        val two = powerStats(listOf(200.0, 100.0))
        approx(150.0, two.top3)
        approx(0.25, two.dropoff)
    }

    @Test
    fun powerStatsZeroPowerHasNoRatioMetrics() {
        val s = powerStats(listOf(0.0, 0.0))
        assertEquals(0.0, s.avg); assertNull(s.dropoff); assertNull(s.cv)
    }

    @Test
    fun restDoesNotChangePowerButChangesDensity() {
        val (s30, d30) = makeSets(30.0)
        val (s180, d180) = makeSets(180.0)
        val a = sessionMetrics(s30, d30)
        val b = sessionMetrics(s180, d180)
        assertEquals(300.0, a.byKind["snatch"]!!.avg)
        assertEquals(300.0, b.byKind["snatch"]!!.avg)
        approx(80.0, a.densityW); approx(20.0, b.densityW)
        assertEquals(20.0, a.activeS); assertEquals(20.0, b.activeS)
        approx(30.0, a.restS); approx(180.0, b.restS)
        approx(20.0 / 30, a.workRestRatio); approx(20.0 / 180, b.workRestRatio)
        assertEquals(4000.0, a.workJ); assertEquals(4000.0, b.workJ)
        assertEquals(mapOf("snatch:L" to 10), a.repsByKindHand)
    }

    @Test
    fun powerFloorCountsQualifying() {
        val s = setOfSnatches(ref)
        assertEquals(3, setMetrics(s, 260.0).qualifying)
        assertEquals(4, setMetrics(s, 250.0).qualifying) // >= floor
        assertEquals(6, setMetrics(s).qualifying)
    }

    @Test
    fun setMetricsValues() {
        val m = setMetrics(setOfSnatches(ref, durationS = 30.0))
        assertEquals(275.0, m.byKind["snatch"]!!.avg)
        assertEquals(setOf("snatch"), m.byKind.keys)
        assertEquals(mapOf("snatch:L" to 6), m.repsByKindHand)
        approx(12.0, m.paceRpm) // 6 reps / 0.5 min
        approx(2400.0, m.workJ)
    }

    @Test
    fun setMetricsExcludesGapNonfiniteAndOtherFromPowerStats() {
        val reps = listOf(
            makeRep(300.0), makeRep(100.0, flags = setOf("gap")), makeRep(Double.NaN, work = 50.0),
            makeRep(500.0, kind = "other", hand = "-"), makeRep(200.0, kind = "swing", hand = "-"),
            makeRep(260.0, flags = setOf("saturated", "low_conf")),
        )
        val m = setMetrics(makeSet(reps, 0.0, 60.0), 250.0)
        assertEquals(2, m.byKind["snatch"]!!.n); assertEquals(280.0, m.byKind["snatch"]!!.avg)
        assertEquals(1, m.byKind["swing"]!!.n)
        assertEquals(setOf("snatch", "swing"), m.byKind.keys)
        assertEquals(mapOf("snatch:L" to 4, "other:-" to 1, "swing:-" to 1), m.repsByKindHand)
        approx(6.0, m.paceRpm)
        approx(1650.0, m.workJ)
        assertEquals(2, m.qualifying)
        assertTrue(!m.workJ.isNaN())
    }

    @Test
    fun setMetricsHandsAreSeparateKeys() {
        val s = makeSet(listOf(makeRep(hand = "L"), makeRep(hand = "R"), makeRep(hand = "R"), makeRep(hand = "?")))
        assertEquals(mapOf("snatch:L" to 1, "snatch:R" to 2, "snatch:?" to 1), setMetrics(s).repsByKindHand)
        assertEquals(4, setMetrics(s).byKind["snatch"]!!.n)
    }

    @Test
    fun emptyInputsDoNotRaise() {
        assertEquals(SetMetrics(emptyMap(), emptyMap(), 0, null, 0.0), setMetrics(makeSet(emptyList(), 0.0, 0.0)))
        assertNull(setMetrics(makeSet(listOf(makeRep()), 5.0, 5.0)).paceRpm)
        val s = sessionMetrics(emptyList(), 0.0)
        assertNull(s.densityW); assertNull(s.workRestRatio)
        assertEquals(0.0, s.workJ); assertEquals(0.0, s.activeS); assertEquals(0.0, s.restS)
        assertTrue(s.byKind.isEmpty() && s.bestEfforts.isEmpty() && s.repsByKindHand.isEmpty())
        assertEquals(0.0, sessionMetrics(emptyList(), 100.0).densityW)
        assertEquals(PowerStats(0, null, null, null, null, null), powerStats(emptyList()))
        assertEquals(emptyMap(), bestEfforts(emptyList()))
    }

    @Test
    fun sessionPoolsSetsAndBestEffortsPerKind() {
        val sets = listOf(
            makeSet(listOf(makeRep(300.0), makeRep(320.0), makeRep(100.0, flags = setOf("gap")),
                makeRep(200.0, kind = "swing", hand = "-")), 0.0, 10.0),
            makeSet(listOf(makeRep(310.0, hand = "R"), makeRep(250.0, kind = "swing", hand = "-")), 40.0, 50.0, 30.0),
        )
        val m = sessionMetrics(sets, 50.0)
        assertEquals(mapOf("snatch:L" to 3, "snatch:R" to 1, "swing:-" to 2), m.repsByKindHand)
        assertEquals(3, m.byKind["snatch"]!!.n); assertEquals(320.0, m.byKind["snatch"]!!.best)
        assertEquals(225.0, m.byKind["swing"]!!.avg)
        assertEquals(setOf(1, 3), m.bestEfforts["snatch"]!!.keys)
        approx(320.0, m.bestEfforts["snatch"]!![1]); approx(310.0, m.bestEfforts["snatch"]!![3])
        assertEquals(setOf(1), m.bestEfforts["swing"]!!.keys)
        approx(250.0, m.bestEfforts["swing"]!![1])
        approx(5 * 400.0, m.workJ)
        approx(40.0, m.densityW)
        assertEquals(20.0, m.activeS); assertEquals(30.0, m.restS)
    }

    @Test
    fun sessionFloorOnlyAffectsQualifying() {
        val s = sessionMetrics(listOf(setOfSnatches(ref), setOfSnatches(ref)), 20.0, 260.0)
        assertEquals(12, s.byKind["snatch"]!!.n)
        assertEquals(6, s.qualifying)
        assertEquals(6, sessionMetrics(listOf(setOfSnatches(ref)), 10.0).qualifying)
    }

    @Test
    fun repsWithoutATrustedPowerNeverQualify() {
        val s = makeSet(listOf(makeRep(300.0), makeRep(900.0, flags = setOf("implausible")), makeRep(300.0, flags = setOf("gap"))))
        assertEquals(1, setMetrics(s, 250.0).qualifying)
        assertEquals(1, setMetrics(s).qualifying)
    }

    @Test
    fun otherRepsNeverQualify() {
        val s = makeSet(listOf(makeRep(300.0), makeRep(900.0, kind = "other", hand = "-")))
        assertEquals(1, setMetrics(s, 250.0).qualifying)
        assertEquals(1, setMetrics(s).qualifying)
        assertEquals(1, sessionMetrics(listOf(s), 10.0, 250.0).qualifying)
    }
}
