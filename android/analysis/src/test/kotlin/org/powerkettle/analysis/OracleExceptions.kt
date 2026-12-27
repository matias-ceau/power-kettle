package org.powerkettle.analysis

/*
 * The named exceptions to "the port equals the Python oracle", each with its reason. Every oracle
 * test compares exactly (global tolerance) except where a set below says otherwise; nothing here
 * loosens a tolerance.
 */

/**
 * The configuration of every comparison with Python: the power of the acceleration as measured
 * (algorithm 5 takes the detrend's constant from it: `segmentPower`, checked against the truth in
 * PipelineTest and IntegrateTest). Everything else runs as in the app.
 */
val PYTHON_CONFIG = AnalysisConfig(detrendPower = false)

/**
 * Live analysis, scenario -> number of leading events that match Python's; the rest diverge by
 * the `peakSign` ruling (Anchors.kt: a sign no θ maximum decides stays undecided, where Python
 * takes +1 and carries the raw eigenvector). `lie_on_side`: see `LiveOracleTest`.
 * `tremor_free_hold`, `live_quiet_hold`: Python ends the set in the middle of a tremor-free overhead hold (after the
 * calibration, the set's start and its three snatches); what follows is checked against the batch.
 */
val LIVE_DIVERGES_AFTER: Map<String, Int> = mapOf("lie_on_side" to 8, "tremor_free_hold" to 5, "live_quiet_hold" to 5)

/**
 * The scenarios with a stretch split at an unbridged gap (Task 16, algorithm 3; the Python oracle
 * keeps one θ plane per stretch). The oracle tests check that exactly these scenarios split.
 */
val SPLIT_AT_GAP: Set<String> = setOf("gap_before_calibration", "gap_open_end", "gap_pull")

/**
 * Of [SPLIT_AT_GAP], the scenarios whose stages and result change with the split, and why. In
 * their [splitRows] the stages are not compared with Python: the anchors there are checked against
 * the simulator's truth ([assertAnchorsMatchTruth]); every row and anchor outside is still
 * compared with Python. Their batch result and live `finish()` are checked against the truth
 * ([RESULT_CHECKED_AGAINST_TRUTH]), their live events up to the gap against Python's and the reps
 * sent after it against the truth ([assertLiveRepsMatchTruth]). `gap_before_calibration` (a gap in
 * a swing's descent, before the calibration window: it loses a pitch rotation, the heading after
 * it is 0.9° off) splits but keeps every stage and the result.
 */
val CHANGED_BY_SPLIT: Map<String, String> = mapOf(
    "gap_pull" to "the fix: the 0.4 s gap mid snatch pull turns the heading by 105°; the stretch's one θ plane " +
        "followed the heading after the gap and lost the reps before it (Python: 5 L reps, 3 of them garbled 'other')",
    "gap_open_end" to "the piece after the gap gets its own axis (1.1° from the piece before it), so the first pass " +
        "already finds the right anchors after the gap and the open region's tilt correction (from the anchored " +
        "segments) takes another path: q differs from the restart on (residual tilt vs the truth 0.34° mean, " +
        "Python 0.37°), apex by at most 2 mm, confidence by at most 0.004; same reps, kinds and flags",
)

/**
 * Scenarios whose batch result (and the live `finish()`, the batch of the live analyser) changed
 * with algorithm 2 or 3 and is therefore checked against `truth.json` instead of the Python oracle:
 * `put_down` and `put_down_swing`, whose last rep is put down from the top (the oracle, algorithm
 * 1, does not count it; their stage checks and live events still compare with Python), and the
 * scenarios of [CHANGED_BY_SPLIT] (a stretch split at an unbridged gap, algorithm 3).
 */
val RESULT_CHECKED_AGAINST_TRUTH: Set<String> = setOf("put_down", "put_down_swing") + CHANGED_BY_SPLIT.keys

/**
 * Scenario -> truth index of the rep whose pull holds an unbridged gap (`gap_pull`, Task 16): it
 * must be reported and flagged "gap"; its kind, hand, power and path are not compared (the data of
 * its pull is missing).
 */
val GAP_REP: Map<String, Int> = mapOf("gap_pull" to 3)

/**
 * Scenarios whose batch paths are checked against the truth ([assertRepPathMatchesTruth]) instead
 * of Python's: `put_down` and `put_down_swing` (algorithm 2), whose set frame (`athleteForward`
 * over the set's velocity) includes the put-down rep's velocity, integrated again with its top:
 * the other reps' paths move by about 1e-6 m, beyond the global tolerance on near-zero values.
 * (Sets split at an unbridged gap are checked against the truth in every scenario.)
 */
val PATHS_CHECKED_AGAINST_TRUTH: Set<String> = setOf("put_down", "put_down_swing")

/**
 * The error message expected where Python's is [python]: its own, except that the still window's
 * test is described as algorithm 4 has it (the gyro steady around its offset). The runs without a
 * still window, and every window found in the scenarios, are the same.
 */
fun expectedError(python: String): String = python.replace(
    "(|gyro| < 0.05 rad/s, |acc| steady within 3 %)",
    "(gyro steady within 0.05 rad/s and below 0.2 rad/s, acc steady within 3 %)",
)
