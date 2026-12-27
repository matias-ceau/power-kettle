package org.powerkettle.analysis

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlinx.serialization.json.JsonObject

/*
 * Incremental analysis while recording: [LiveAnalyser], port of `live.py` (its module docstring is
 * the full account: windows, checkpoints, carried state, event rules, known differences from the
 * batch result).
 *
 * [LiveAnalyser.feed] takes the samples of each BLE packet and returns the events that became
 * certain; [LiveAnalyser.finish] returns the batch result ([analyseRun] on everything fed), which
 * is authoritative (live events are a preview of it).
 *
 * In short: the samples are scaled as they arrive. Until the first still window is found
 * (searched incrementally) nothing else happens; from then on the accelerometer is also corrected
 * by g / |g measured|. Whenever PROCESS_EVERY_S of new data has arrived, [motionStages] is re-run
 * on a window from a checkpoint to the newest sample. The window's orientation starts from the
 * orientation, working gyro bias, forward and motion sums carried over from the run that set the
 * checkpoint. A window's stretches are split at its unbridged gaps as the batch's (Anchors.kt);
 * the motion sums carried are those of the piece holding the checkpoint. A checkpoint is final
 * data only: CONTEXT_S before the pending low (before the newest sample when no rep is pending),
 * moved back to a sample outside every static window; the last sample of a floor rest the bell
 * has left; with no rep pending, MAX_WINDOW_S before the newest sample inside a hand-held static
 * window. Every checkpoint is a valid sample with no invalid sample within GAP_INTERP_MAX_S plus
 * the gap guards (+2) on either side.
 *
 * Memory: the raw rows received are all kept (12 bytes each: [finish]'s input), the scaled rows
 * only from the current window start on (less the margin [clean] reads before it), or all of them
 * until the run is calibrated; rows before a checkpoint are never processed again. Buffers grow
 * by at most GROWTH_STEP rows at a time and never shrink: after a long window (a long floor rest)
 * or a late or failed calibration (every row is kept until then) the scaled buffers keep the size
 * they reached, bounded by that window or by the rows before the calibration.
 *
 * Events, in this order: [CalibrationEvent] once; per set [SetStart] (just before its first rep),
 * a [RepEvent] per rep as soon as its top is confirmed (lockout: a hand-held static window at
 * least floorMaxHeightM above the low that has ended or lasted LOCKOUT_CONFIRM_S; swing top: θ
 * risen prominenceDeg above its minimum since the low and the bell falling faster than
 * DESCENT_MIN_MS; otherwise, late, the window's own top anchor), [SetEnd] when the floor rest
 * after the set is confirmed (a rest that continues a lockout, by the height gained since, is a
 * tremor-free overhead hold and ends nothing: once the low before it has left the window,
 * [refineRests] cannot tell, and Python ends the set there); a [Warning] for each gap in the
 * sample indices. `toJson()` gives Python's event dicts.
 *
 * Samples must arrive in order. Rows already received (a duplicate or overlapping packet, e.g. a
 * BLE retransmit) are dropped; a packet whose first index lies more than RING_TOLERANCE_SAMPLES
 * before the previous packet's is a new run and throws IllegalArgumentException (Python's
 * ValueError): use a new [LiveAnalyser] per run.
 *
 * Deliberate divergence (see `peakSign` in Anchors.kt): a forward sign the motion has not decided
 * stays undecided (null) in the carried motion sums, where Python carries a +1 decision; a later
 * window may still decide it.
 */

const val PROCESS_EVERY_S = 0.25 // re-run the stages once this much new data has arrived
const val CONTEXT_S = 2.0 // the window starts this long before the pending low (prominence, filters)
const val MAX_WINDOW_S = 6.0 // a window inside a long hand-held hold is cut to this length
const val DESCENT_MIN_MS = 0.5 // m/s: falling speed that confirms a swing top
const val LOCKOUT_CONFIRM_S = 0.15 // a lockout still going on confirms a top once it lasts this long
private const val INITIAL_CAPACITY = 4096 // rows of a buffer's first allocation
private const val GROWTH_STEP = 1 shl 16 // rows a buffer grows by at most (doubling below that)
private const val MAX_ROWS = Int.MAX_VALUE / 6 // rows the buffers can hold (6 int16 per row)

/**
 * The rule that confirms the top of a rep after the low at row [low], given the first [n] rows of
 * data (shared by [LiveAnalyser], which applies it to the data received, and the batch's
 * `withPutDownTops`, which replays it sample by sample): the first hand-held static window of
 * [held] after the low (ended, or lasting LOCKOUT_CONFIRM_S) that [height] puts at least
 * `floorMaxHeightM` above the low (a lockout), else the θ minimum since the low (a swing top) once
 * θ has risen `prominenceDeg` above it and the bell falls faster than DESCENT_MIN_MS (vertical
 * velocity integrated from the low). [height]: the lockout's height over the low with the top as a
 * zero-velocity anchor (not used for a swing top); [tilt]: θ of rows [low, n). Null if nothing is confirmed (yet).
 */
internal fun confirmTop(
    low: Int, n: Int, held: List<IntRange>, fs: Double, acfg: AnchorConfig, aCom: Mat, t: DoubleArray,
    height: (Anchor) -> Double, tilt: () -> DoubleArray,
): Anchor? {
    val grown = ceil(LOCKOUT_CONFIRM_S * fs - 1e-9).toInt()
    for (w in held) {
        val a = w.first
        val b = min(w.last + 1, n) // data to row n only
        if (a <= low || a >= n || (b == n && b - a < grown)) continue // still growing and short: wait
        val top = Anchor(a, b - 1, AnchorKind.TOP_LOCKOUT)
        if (height(top) >= acfg.floorMaxHeightM) return top // false for NaN
    }
    val th = tilt()
    if (th.isEmpty()) return null
    var im = 0 // np.argmin: the first minimum, or the first NaN
    for (j in th.indices) {
        if (th[j].isNaN()) { im = j; break }
        if (th[j] < th[im]) im = j
    }
    if (!(npMax(th, im, th.size) - th[im] >= Math.toRadians(acfg.prominenceDeg))) return null
    val parts = DoubleArray(n - 1 - low) { // from v = 0 at the low
        val i = low + it
        0.5 * (aCom[i + 1, 2] + aCom[i, 2]) * (t[i + 1] - t[i])
    }
    if (!(pairwiseSum(parts) < -DESCENT_MIN_MS)) return null // false for NaN (a gap): wait for the next low
    return Anchor(low + im, low + im, AnchorKind.TOP_SWING)
}

/**
 * Rows [from, to] for the athlete frame of the rep whose low is row [low], clipped to the piece of
 * [stretches] holding the low where an unbridged gap splits its stretch (the heading differs on
 * the other side), as the batch's per-piece set frame; [from]..[to] where nothing is split.
 */
internal fun frameRows(stretches: List<Stretch>, from: Int, low: Int, to: Int): IntRange {
    val k = stretches.indexOfFirst { low < it.s1 }.let { if (it < 0) stretches.size - 1 else it }
    val piece = stretches[k]
    val next = stretches.getOrNull(k + 1)
    val a = if (piece.afterGap) max(from, piece.s0) else from
    val b = if (next != null && next.afterGap && next.s0 <= to) next.s0 - 1 else to
    return a..b
}

/** An event of [LiveAnalyser.feed]; [toJson] is Python's event dict (same keys, in the same order). */
sealed interface LiveEvent {
    fun toJson(): JsonObject
}

private fun eventJson(vararg fields: Pair<String, Any?>): JsonObject = jsonable(linkedMapOf(*fields)) as JsonObject

/** Sent once, when the first still window is found (ok false: it cannot calibrate, the reason the only warning). */
data class CalibrationEvent(val ok: Boolean, val warnings: List<String>) : LiveEvent {
    override fun toJson() = eventJson("type" to "calibration", "ok" to ok, "warnings" to warnings)
}

/**
 * Just before the first rep of set [set] (0-based within this run, as every live event's set
 * number; [SessionAnalysis] numbers sets from 1 across the session); [t] (s since the run's first
 * sample) is when the bell left the floor.
 */
data class SetStart(val set: Int, val t: Double) : LiveEvent {
    override fun toJson() = eventJson("type" to "set_start", "set" to set, "t" to t)
}

/**
 * Rep [rep] (0-based within the set) of set [set], sent once its top is confirmed. [flags] sorted;
 * [path] the side view [x, z] (m, athlete frame) from the low to the end of the top known so
 * far, rounded to 3 decimals (NaN where unknown).
 */
data class RepEvent(
    val set: Int,
    val rep: Int,
    val kind: String,
    val hand: String,
    val powerW: Double,
    val peakPowerW: Double,
    val peakVelocityMs: Double,
    val apexM: Double,
    val flags: List<String>,
    val path: List<DoubleArray>,
) : LiveEvent {
    override fun toJson() = eventJson(
        "type" to "rep", "set" to set, "rep" to rep, "kind" to kind, "hand" to hand, "power_w" to powerW,
        "peak_power_w" to peakPowerW, "peak_velocity_ms" to peakVelocityMs, "apex_m" to apexM, "flags" to flags,
        "path" to path,
    )
}

/** When the floor rest after set [set] is confirmed; [t] is the set's last sample, [metrics] those of its live reps. */
data class SetEnd(val set: Int, val t: Double, val metrics: SetMetrics) : LiveEvent {
    override fun toJson() = eventJson("type" to "set_end", "set" to set, "t" to t, "metrics" to metrics)
}

/** A gap in the sample indices. */
data class Warning(val message: String) : LiveEvent {
    override fun toJson() = eventJson("type" to "warning", "message" to message)
}

/** `np.round(x, 3)`: rint(x * 1000) / 1000. */
private fun round3(x: Double): Double = Math.rint(x * 1000.0) / 1000.0

/** State at a checkpoint (the window's first sample). */
private class Carry(
    val q: DoubleArray, // (4,) world <- sensor
    val bias: DoubleArray, // (3,) working gyro bias, rad/s
    val forward: DoubleArray, // (3,) rest-based (fallback) forward in force
    val motion: StretchMotion?, // sums over the stretch before the checkpoint (null: it starts)
    val suspect: Boolean, // orientation suspect there (after a gap it could not correct)
)

/** Velocity, position and power of a window. */
private class Integrated(val v: Mat, val pos: Mat, val p: DoubleArray)

/**
 * Incremental analysis of one run. [rateHz], [accRangeG] and [gyroRangeDps] are those of the run;
 * [rateEstimated] is passed to the [Run] that [finish] analyses (false adds the nominal-rate
 * warning); [priorCalib] as in [analyseRun] (a reconnect: its mounting is kept).
 *
 * Not thread-safe: call [feed], [startsNewRun] and [finish] from one thread (or serialise them).
 *
 * Runs: a box restart sets the sample index back to 0, and [feed] rejects a packet whose first
 * index lies more than RING_TOLERANCE_SAMPLES before the previous packet's ([startsNewRun] says so
 * before feeding: start a new LiveAnalyser, with this run's calibration as [priorCalib]). A
 * restart within RING_TOLERANCE_SAMPLES of the previous run's start (a box that restarts in its
 * first 4 s of streaming) cannot be told from a retransmit by the indices alone: its packets are
 * taken as rows already received and dropped. So the app must also split runs on the connection
 * and status signals (a reconnect, a status whose streaming flag dropped; part 3), not on the
 * indices only.
 */
class LiveAnalyser(
    private val bell: BellProfile,
    private val cfg: AnalysisConfig,
    private val rateHz: Double,
    private val accRangeG: Int,
    private val gyroRangeDps: Int,
    private val rateEstimated: Boolean = false,
    private val priorCalib: Calibration? = null,
) {
    private var first: Long? = null // sensor sample index of row 0
    private var lastFirst = 0L // highest first index fed
    private var n = 0 // rows received (gaps included)
    private var raw = ShortArray(0) // the rows received, packed (no rows for gaps)
    private var rawRows = 0
    // scaled rows [base, n) at buffer row (row - base); rows past n: NaN / false
    private var base = 0
    private var cap = 0
    private var acc = DoubleArray(0)
    private var gyro = DoubleArray(0)
    private var valid = BooleanArray(0)
    private var sat = BooleanArray(0)
    private var finished = false
    private val gaps = ArrayList<Pair<Long, Long>>()
    private val tickEvery = max(1, ceil(PROCESS_EVERY_S * rateHz).toInt())
    private var lastTick = 0 // rows at the last tick

    // calibration
    private var calib: Calibration? = null
    private var accK = 1.0 // accelerometer scale correction g / g_measured, once calibrated
    private var failed = false
    private var calFrom = 0 // first row a still window not yet rejected may start at

    // window and event state (global row indices)
    private var w0 = 0
    private var carry: Carry? = null // null: the window starts at row 0 (real calibration)
    private var resting = false
    private var after = -1 // anchors ending at or before this row are dealt with
    private var low: Int? = null // low of the pending rep
    private var restEnd: Int? = null // last row of the latest rest passed (on the floor, or a hold that reads as one)
    private var heldHeight: Double? = null // height over its low of the lockout at row [after]; null: not in one
    private var setStart: Int? = null // first row of the coming / current set
    private var inSet = false
    private var nSets = 0
    private var setReps = ArrayList<Rep>()
    private val quietRuns = HashMap<Long, Boolean>() // (first row shl 32 or end row) of an ended static run -> tremorQuiet
    private val twiddles = FftTwiddles() // the tremor FFT's tables, kept while the length does not change

    /**
     * Tests: called with (the lockout height on its own segment, the height from the whole
     * window's integration) whenever the window computes the first ([Window.heightOf]).
     */
    internal var heightCheck: ((Double, Double) -> Unit)? = null

    /** Tilt corrections after a gap per window (the tests force 0, as Python's monkeypatch). */
    internal var gapTiltMaxIter = GAP_TILT_MAX_ITER

    /** The current window's first row (a checkpoint) and its length in rows (tests). */
    internal val windowStart: Int get() = w0
    internal val windowRows: Int get() = n - w0

    /** Rows a buffer's first allocation holds (tests force small buffers). */
    internal var initialRows = INITIAL_CAPACITY

    /** First scaled row kept, rows the scaled buffers hold and raw rows held (tests). */
    internal val scaledFrom: Int get() = base
    internal val scaledCapacity: Int get() = cap
    internal val rawCapacity: Int get() = raw.size / 6

    // -------------------------------------------------------------------------------- input
    /**
     * Adds consecutive samples ([raw]: int16 n x 6, row-major: acc xyz, gyro xyz counts) starting
     * at sensor sample index [firstIndex]; returns the new events.
     */
    fun feed(firstIndex: Long, raw: ShortArray): List<LiveEvent> {
        check(!finished) { "finish() was called: start a new LiveAnalyser" }
        require(raw.size % 6 == 0) { "raw must have shape (n, 6), got ${raw.size} values" }
        if (raw.isEmpty()) return emptyList()
        val events = ArrayList<LiveEvent>()
        var index = firstIndex
        var data = raw
        val f0 = first ?: index.also { first = it; lastFirst = it }
        require(!startsNewRun(index)) {
            "sample index went backwards ($index after ${f0 + n - 1}): start a new LiveAnalyser per run"
        }
        var row0 = index - f0
        require(row0 + raw.size / 6 <= MAX_ROWS) {
            "sample index $index lies $row0 samples after the run's first ($f0), more than a run can hold: corrupt index?"
        }
        lastFirst = max(lastFirst, index)
        if (row0 < n) { // a duplicate or overlapping packet: keep the rows not seen yet
            val skip = n - row0
            if (skip >= data.size / 6) return emptyList()
            data = data.copyOfRange((6 * skip).toInt(), data.size)
            index = f0 + n
            row0 = n.toLong()
        }
        val len = data.size / 6
        if (row0 > n) {
            gaps.add((f0 + n - 1) to index)
            events.add(Warning("data gap: ${row0 - n} samples missing at t = ${pyFixed(n / rateHz, 2)} s"))
        }
        val r0 = row0.toInt()
        val rows = r0 + len
        growRaw(rawRows + len)
        grow(rows)
        val imu = scaleRun(Run(LongArray(len) { index + it }, data, emptyList(), emptyList(), rateHz, accRangeG, gyroRangeDps))
        System.arraycopy(data, 0, this.raw, 6 * rawRows, 6 * len)
        rawRows += len
        for (k in 0 until len) {
            val i = r0 + k - base
            valid[i] = true
            sat[i] = imu.saturated[k]
            for (j in 0 until 3) {
                acc[3 * i + j] = imu.acc.data[3 * k + j] * accK
                gyro[3 * i + j] = imu.gyro.data[3 * k + j]
            }
        }
        n = rows
        applyGapGuards(r0)
        if (n - lastTick >= tickEvery) {
            events += tick()
            lastTick = n
        }
        return events
    }

    /**
     * True when [feed] would reject [firstIndex] as going backwards: more than
     * RING_TOLERANCE_SAMPLES before the highest first index fed (false before anything is fed).
     * Such a packet belongs to a new run (see the class comment for the restart this cannot see).
     */
    fun startsNewRun(firstIndex: Long): Boolean = first != null && firstIndex < lastFirst - RING_TOLERANCE_SAMPLES

    /**
     * [analyseRun] on every sample fed (throws like it): the end-of-session preview, analysed with
     * the rate given to the constructor (nominal or the app's estimate: the analyser sees no
     * statuses). It ends the feeding ([feed] then throws IllegalStateException; finish() may be
     * called again): the scaled buffers are released first, and the raw rows are handed to the
     * analysis as they are (one copy only if their buffer is larger than the rows held).
     *
     * Not the stored session result: that is
     * `analyseSession(toRecording(readRawLog(file, allowTruncatedTail = true)))` on the saved
     * `.pkraw` (its statuses give the fitted rate), so that re-analysing the file after an
     * algorithm version bump reproduces the stored result of the same version.
     */
    fun finish(): SessionResult {
        val f0 = first ?: throw IllegalArgumentException("no samples fed")
        finished = true
        base = n
        cap = 0
        acc = DoubleArray(0)
        gyro = DoubleArray(0)
        valid = BooleanArray(0)
        sat = BooleanArray(0)
        if (raw.size != 6 * rawRows) raw = raw.copyOf(6 * rawRows)
        return analyseRun(finishedRun(f0), bell, cfg, priorCalib = priorCalib)
    }

    /** The [Run] of the rows received (sample indices from the gaps: every row of [0, n) outside them). */
    private fun finishedRun(f0: Long): Run {
        val index = LongArray(rawRows)
        var k = 0
        var next = f0 // the next sample index received
        for ((lastBefore, firstAfter) in gaps) {
            while (next <= lastBefore) index[k++] = next++
            next = firstAfter
        }
        while (k < rawRows) index[k++] = next++
        return Run(index, raw, gaps.toList(), emptyList(), rateHz, accRangeG, gyroRangeDps, rateEstimated = rateEstimated)
    }

    /** Room in the raw buffer for [rows] rows: it doubles, by GROWTH_STEP rows at most. */
    private fun growRaw(rows: Int) {
        val cap = raw.size / 6
        if (rows <= cap) return
        raw = raw.copyOf(6 * min(MAX_ROWS, max(rows, cap + min(max(cap, initialRows), GROWTH_STEP))))
    }

    /**
     * Room in the scaled buffers for rows up to [rows]: drops the rows before [keepFrom] first
     * (moving the rest to the buffers' start), then grows them (by at most GROWTH_STEP rows) to
     * half as much again as the rows in use, so that the rows kept are moved once per half of
     * them received at most.
     */
    private fun grow(rows: Int) {
        if (rows - base <= cap) return
        val keep = keepFrom()
        if (keep > base) {
            val m = n - keep // rows kept
            System.arraycopy(acc, 3 * (keep - base), acc, 0, 3 * m)
            System.arraycopy(gyro, 3 * (keep - base), gyro, 0, 3 * m)
            System.arraycopy(valid, keep - base, valid, 0, m)
            System.arraycopy(sat, keep - base, sat, 0, m)
            java.util.Arrays.fill(acc, 3 * m, 3 * cap, Double.NaN)
            java.util.Arrays.fill(gyro, 3 * m, 3 * cap, Double.NaN)
            java.util.Arrays.fill(valid, m, cap, false)
            java.util.Arrays.fill(sat, m, cap, false)
            base = keep
        }
        val used = rows - base
        val want = used + used / 2
        if (cap >= want) return
        val c = min(MAX_ROWS, max(used, min(max(want, initialRows), cap + GROWTH_STEP)))
        acc = acc.copyOf(3 * c).also { java.util.Arrays.fill(it, 3 * cap, 3 * c, Double.NaN) }
        gyro = gyro.copyOf(3 * c).also { java.util.Arrays.fill(it, 3 * cap, 3 * c, Double.NaN) }
        valid = valid.copyOf(c)
        sat = sat.copyOf(c)
        cap = c
    }

    /**
     * The first row that can still be read: 0 until calibrated (the still window search and
     * [calibrate] read from row 0), [n] once calibration failed (nothing is processed), else the
     * window start less the rows [clean] reads before it.
     */
    private fun keepFrom(): Int = when {
        failed -> n
        calib == null -> 0
        else -> max(base, min(n, w0 - cleanMargin))
    }

    /** Rows [clean] looks at on either side of a row: an orientation gap bridge and its gap guards. */
    private val cleanMargin = ceil(GAP_INTERP_MAX_S * rateHz).toInt() + GAP_GUARD_SAMPLES + 2

    /**
     * Invalidates the samples next to each gap, as [scaleRun] does (also those of a gap whose
     * guard reaches into the samples just added).
     */
    private fun applyGapGuards(row0: Int) {
        val f0 = first!!
        for (g in gaps.indices.reversed()) {
            val (lastBefore, firstAfter) = gaps[g]
            val lo = max(0L, lastBefore - f0 - (GAP_GUARD_SAMPLES - 1)).toInt()
            val hi = min(n.toLong(), firstAfter - f0 + GAP_GUARD_SAMPLES).toInt()
            if (hi <= row0 - GAP_GUARD_SAMPLES) break
            for (i in max(lo, base) until hi) valid[i - base] = false // rows before base are never read
        }
    }

    /** Rows [lo, hi) as [ImuData] (copies; t on the session clock, as in [scaleRun]). */
    private fun imu(lo: Int, hi: Int): ImuData {
        check(lo >= base) { "row $lo was dropped (rows kept from $base)" }
        val a = lo - base
        val b = hi - base
        return ImuData(
            DoubleArray(hi - lo) { (lo + it).toDouble() / rateHz }, Mat(hi - lo, 3, acc.copyOfRange(3 * a, 3 * b)),
            Mat(hi - lo, 3, gyro.copyOfRange(3 * a, 3 * b)), valid.copyOfRange(a, b), sat.copyOfRange(a, b),
            rateHz, first!! + lo,
        )
    }

    // ------------------------------------------------------------------------- processing
    private fun tick(): List<LiveEvent> {
        if (failed) return emptyList()
        val events = ArrayList<LiveEvent>()
        if (calib == null) {
            events += tryCalibrate()
            if (calib == null) return events
        } else if (resting && staticMask(imu(lastTick, n)).all { it }) {
            return events // still resting on the floor: nothing can change
        }
        return events + process()
    }

    private fun tryCalibrate(): List<LiveEvent> {
        val ccfg = cfg.calibration
        val found = try {
            findStillWindow(imu(calFrom, n), ccfg)
        } catch (e: CalibrationError) {
            // a window starting this early would have been complete and was rejected
            val need = ceil(ccfg.stillSeconds * rateHz - 1e-9).toInt()
            val k = max(1, Math.rint(SMOOTH_SECONDS * rateHz).toInt())
            calFrom = max(calFrom, n - need - k)
            return emptyList()
        }
        val win = (calFrom + found.first)..(calFrom + found.last)
        var c = try {
            calibrate(imu(0, n), bell, ccfg, window = win)
        } catch (e: CalibrationError) {
            failed = true
            return listOf(CalibrationEvent(false, listOf(e.message ?: "")))
        }
        if (priorCalib != null) c = withMounting(c, priorCalib)
        calib = c
        accK = G / c.gMeasured // as analyseRun (correctAccScale)
        for (i in 0 until 3 * (n - base)) acc[i] *= accK
        return listOf(CalibrationEvent(true, c.warnings + preCalibrationWarning(c, rateHz)))
    }

    private fun process(): List<LiveEvent> {
        val w0 = this.w0
        val imu = imu(w0, n)
        val c = carry
        val cal = calib!!.let { if (c == null) it else it.copy(q0 = c.q, gyroBias = c.bias, still = 0..0) }
        val m = motionStagesWith(
            imu, cal, bell, cfg, c?.forward, c?.motion, c?.suspect ?: false, gapTiltMaxIter,
            quiet = { a, b -> quietRun(imu, w0 + a, w0 + b) },
        )
        // local row -> its stretch piece's forward (in a rest: the stretch after it)
        val win = Window(
            w0, imu, cal, m, { i -> (m.stretches.firstOrNull { i < it.s1 } ?: m.stretches.last()).forward }, bell.massKg,
            cfg, heightCheck,
        )
        val anchors = m.anchors.map { Anchor(it.i0 + w0, it.i1 + w0, it.kind) }
        val events = advance(win, anchors)

        val last = anchors.lastOrNull()
        resting = low == null && last != null && last.kind == AnchorKind.REST && last.i1 == n - 1
        moveCheckpoint(win)
        return events
    }

    /**
     * Whether the static run of rows [a, b) (global; [imu] holds the window's rows from w0 on) is
     * quiet enough for a rest ([tremorQuiet]): it reads the accelerometer rows alone, which do not
     * change once received and scaled, so a run that has ended (before the window's last row)
     * keeps its decision for the later windows that hold it; those of runs starting before the
     * window start are dropped.
     */
    private fun quietRun(imu: ImuData, a: Int, b: Int): Boolean {
        val key = a.toLong() shl 32 or b.toLong()
        quietRuns[key]?.let { return it }
        val acfg = cfg.anchors
        val quiet = tremorQuiet(imu.acc.slice(a - w0, b - w0), imu.fs, acfg.tremorBand, acfg.tremorRmsMax, twiddles)
        if (b < n) {
            quietRuns.keys.removeIf { (it shr 32).toInt() < w0 }
            quietRuns[key] = quiet
        }
        return quiet
    }

    /** Walks the anchors past those dealt with, emitting events (see the file comment). */
    private fun advance(win: Window, anchors: List<Anchor>): List<LiveEvent> {
        val events = ArrayList<LiveEvent>()
        while (true) {
            val lo = low
            if (lo == null) {
                val nxt = anchors.firstOrNull { it.i1 > after } ?: break
                val h = heldHeight?.let { it + win.rise(after - win.w0, Anchor(nxt.i0 - win.w0, nxt.i1 - win.w0, nxt.kind)) }
                after = nxt.i1
                heldHeight = if (nxt.kind == AnchorKind.LOW) null else h
                if (nxt.kind == AnchorKind.REST) {
                    if (h != null && h >= cfg.anchors.floorMaxHeightM) { // false for NaN
                        restEnd = nxt.i1 // still the lockout, whose low has left the window
                        continue
                    }
                    heldHeight = null
                    if (inSet) events.add(endSet(nxt))
                    restEnd = nxt.i1
                    setStart = nxt.i1 + 1
                } else if (nxt.kind == AnchorKind.LOW) {
                    low = nxt.i0
                    if (!inSet && setStart == null) setStart = nxt.i0 // no rest before the set: its first anchor
                }
                continue // a top whose rep was already reported is skipped
            }
            val nxt = anchors.firstOrNull { it.i0 > lo }
            if (nxt == null) {
                val found = win.liveTop(lo - win.w0, cfg) ?: break
                if (win.correctionPending(lo - win.w0)) break
                val (top, arrays) = found
                events += emitRep(win, Anchor(top.i0 + win.w0, top.i1 + win.w0, top.kind), arrays)
            } else if (nxt.kind == AnchorKind.TOP_SWING || nxt.kind == AnchorKind.TOP_LOCKOUT) {
                if (win.correctionPending(lo - win.w0)) break
                events += emitRep(win, nxt, Integrated(win.m.v, win.m.pos, win.m.P))
            } else { // a rest (the final backswing's set-down) or a low: no rep from this low
                low = null
            }
        }
        return events
    }

    private fun emitRep(win: Window, top: Anchor, arrays: Integrated): List<LiveEvent> {
        val events = ArrayList<LiveEvent>()
        val lo = low!!
        if (!inSet) {
            val start = setStart ?: lo.also { setStart = it }
            inSet = true
            setReps = ArrayList()
            events.add(SetStart(nSets, start / rateHz))
        }
        val (v, pos, p) = Triple(arrays.v, arrays.pos, arrays.p)
        val w0 = win.w0
        val imu = win.imu
        val seg = RepSegment(lo - w0, top.i0 - w0, top.i1 - w0, top.i1 - w0)
        val met = repMetrics(seg, imu.t, v, pos, p, imu.valid, imu.saturated, win.m.suspect)
        val feats = repFeatures(seg, win.m.q, win.calib, pos, imu.t)
        val c = classify(feats, cfg.classifier)
        val flags = met.flags
        if (c.confidence < cfg.classifier.lowConf || "orientation" in flags || "implausible" in flags) flags.add("low_conf")
        val rep = Rep(
            lo, top.i0, top.i1, -1, c.kind, c.hand, c.confidence, feats, flags, met.powerW, met.peakPowerW,
            met.peakVelocityMs, met.workConJ, Double.NaN, met.apexM, met.conDurationS, Double.NaN, // need the next low
        )
        val fwd = athleteForward(v, win.frameRows(max(0, setStart!! - w0), seg.iLow, seg.iTopEnd), win.forwardAt(seg.iLow))
        val path = repPath(pos, seg, fwd, fs = rateHz)
        events.add(RepEvent(
            nSets, setReps.size, c.kind, c.hand, rep.powerW, rep.peakPowerW, rep.peakVelocityMs, rep.apexM,
            flags.sorted(), List(path.rows) { k -> doubleArrayOf(round3(path[k, 0]), round3(path[k, 2])) },
        ))
        setReps.add(rep)
        low = null
        after = top.i1
        heldHeight = if (top.kind == AnchorKind.TOP_LOCKOUT) pos[(seg.iTop + seg.iTopEnd) / 2, 2] - pos[seg.iLow, 2] else null
        return events
    }

    private fun endSet(rest: Anchor): LiveEvent {
        val i0 = setStart!!
        val i1 = rest.i0 - 1
        val s = SetResult(setReps, i0, i1, i0 / rateHz, i1 / rateHz, 0.0)
        val ev = SetEnd(nSets, s.tEnd, setMetrics(s, cfg.powerFloorW))
        inSet = false
        setReps = ArrayList()
        nSets++
        return ev
    }

    /** Moves the window start forward to the latest final checkpoint (file comment). */
    private fun moveCheckpoint(win: Window) {
        val w0 = win.w0
        val m = win.m
        val static = m.static ?: staticMask(win.imu)
        val clean = clean(w0)
        var target = 0 // local row; 0 keeps the window start
        val ref = (low ?: (n - 1)) - Math.rint(CONTEXT_S * rateHz).toInt() - w0
        if (ref > 0) { // the last moving (clean, not static) row at or before ref
            var k = min(ref, clean.size - 1)
            while (k >= 0 && !(clean[k] && !static[k])) k--
            if (k >= 0) target = k
        }
        val end = restEnd?.let { it - w0 }
        if (end != null && 0 < end && end < n - 1 - w0 && clean[end]) {
            target = max(target, end) // the last sample of a floor rest the bell has left
        }
        val c = n - 1 - w0 - Math.rint(MAX_WINDOW_S * rateHz).toInt()
        if (low == null && c > target && static[c] && clean[c] &&
            m.rawAnchors.none { it.kind == AnchorKind.REST && it.i0 <= c && c <= it.i1 }
        ) {
            target = c // inside a long hand-held static window
        }
        if (target > 0) {
            val st = m.stretches.firstOrNull { target < it.s1 } ?: m.stretches.last() // a piece after a gap: its own sums
            var motion: StretchMotion? = null // the stretch starts at the checkpoint (it ends a rest)
            if (st.s0 < target) { // sums over the stretch's (piece's) part before the checkpoint
                val prior = if (st.s0 == 0) carry?.motion else null
                val sums = motionSums(
                    m.q.slice(st.s0, target), win.calib, m.kin.omegaW.slice(st.s0, target),
                    win.imu.valid.copyOfRange(st.s0, target), prior,
                )
                motion = StretchMotion(sums.uu, sums.moving, st.motion.signRef) // decided on the window's data
            }
            carry = Carry(m.q.row(target), m.bias.row(target), st.hint.copyOf(), motion, m.suspect[target])
            this.w0 = w0 + target
        }
    }

    /**
     * (n - w0) per row of [w0, n): valid, and no invalid sample within ±r rows, r covering an
     * orientation gap bridge and its gap guards (a window starting at or next to a gap would hold
     * the orientation still across the gap); false where those rows are not all received yet.
     */
    private fun clean(w0: Int): BooleanArray {
        val r = cleanMargin
        val lo = max(0, w0 - r)
        check(lo >= base) { "row $lo was dropped (rows kept from $base)" }
        val size = n - lo
        val bad = IntArray(size + 1)
        for (i in 0 until size) bad[i + 1] = bad[i] + if (valid[lo + i - base]) 0 else 1
        return BooleanArray(n - w0) { k ->
            val row = w0 + k
            val a = max(row - r, 0) - lo
            val b = row + r + 1 - lo
            b <= size && bad[b] - bad[a] == 0
        }
    }
}

/** One run of the stages on rows [w0, n) (local rows below are relative to w0). */
private class Window(
    val w0: Int,
    val imu: ImuData,
    val calib: Calibration,
    val m: Motion,
    val forwardAt: (Int) -> DoubleArray, // local row -> its stretch's forward (θ plane)
    val massKg: Double,
    val cfg: AnalysisConfig,
    val heightCheck: ((Double, Double) -> Unit)? = null,
) {
    /** [frameRows] on the window's stretches. */
    fun frameRows(from: Int, low: Int, to: Int): IntRange = frameRows(m.stretches, from, low, to)

    /**
     * The orientation from local row [low] on is suspect (after an unbridged gap) and the region
     * is still open (no static window yet): more anchors may yet correct it ([motionStages]), so
     * the rep waits.
     */
    fun correctionPending(low: Int): Boolean {
        if (!m.suspectOpen) return false
        for (i in low until m.suspect.size) if (m.suspect[i]) return true
        return false
    }

    /** (v, pos, P) with [top] added after the low at local row [low] (also added, should the window's own detection have lost it). */
    fun withTop(low: Int, top: Anchor): Integrated {
        val anchors = ArrayList(m.anchors)
        if (m.anchors.none { it.kind == AnchorKind.LOW && it.i0 == low }) anchors.add(Anchor(low, low, AnchorKind.LOW))
        anchors.add(top)
        anchors.sort()
        val v = segmentVelocity(m.kin.aCom, imu.t, anchors)
        val pos = segmentPosition(v, imu.t, anchors)
        return Integrated(v, pos, cfg.powerOf(m.kin.aCom, v, imu.t, anchors, massKg))
    }

    /**
     * The height of [top] over the low at local row [low] (z at the top's middle row less z at the
     * low) of the position [withTop] integrates. When the low (the window's last anchor) is
     * followed directly by [top] and no earlier anchor reaches the low, the low is the position's
     * last restart before the top's middle row and the velocity there is that of the one segment
     * low -> top: so it is integrated on rows [low, middle] alone, with the same anchors and the
     * same operations (as `heightOver` in Reps.kt does); otherwise from [withTop].
     */
    fun heightOf(low: Int, top: Anchor): Double {
        val mid = (top.i0 + top.i1) / 2
        val alone = top.i0 > low && m.anchors.all { it.i1 < low || (it.kind == AnchorKind.LOW && it.i0 == low && it.i1 == low) }
        if (!alone) return withTop(low, top).let { it.pos[mid, 2] - it.pos[low, 2] }
        val a = listOf(Anchor(0, 0, AnchorKind.LOW), Anchor(top.i0 - low, top.i1 - low, top.kind))
        val t = imu.t.copyOfRange(low, mid + 1)
        val pos = segmentPosition(segmentVelocity(m.kin.aCom.slice(low, mid + 1), t, a), t, a)
        val h = pos[mid - low, 2] - pos[0, 2]
        heightCheck?.invoke(h, withTop(low, top).let { it.pos[mid, 2] - it.pos[low, 2] })
        return h
    }

    /**
     * How far the bell rose between local row [from], at rest, and the middle of the window
     * [to]: 0 when [to] began by then, NaN when [from] is before this window.
     */
    fun rise(from: Int, to: Anchor): Double {
        if (to.i0 <= from) return 0.0
        if (from < 0) return Double.NaN
        val mid = (to.i0 + to.i1) / 2
        val a = listOf(Anchor(0, 0, AnchorKind.LOW), Anchor(to.i0 - from, to.i1 - from, to.kind))
        val t = imu.t.copyOfRange(from, to.i1 + 1)
        return segmentPosition(segmentVelocity(m.kin.aCom.slice(from, to.i1 + 1), t, a), t, a)[mid - from, 2]
    }

    /**
     * (top anchor, (v, pos, P) with it) confirmed after the low at local row [low] (the window's
     * last anchor), or null (rules in the file comment).
     */
    fun liveTop(low: Int, cfg: AnalysisConfig): Pair<Anchor, Integrated>? {
        val acfg = cfg.anchors
        val n = imu.t.size
        val top = confirmTop(
            low, n, m.heldWins ?: staticWindows(imu, acfg).second, imu.fs, acfg, m.kin.aCom, imu.t,
            height = { top -> heightOf(low, top) },
            tilt = { stretchTilt(m.q, calib, m.stretches, low, n) },
        ) ?: return null
        return top to withTop(low, top)
    }
}
