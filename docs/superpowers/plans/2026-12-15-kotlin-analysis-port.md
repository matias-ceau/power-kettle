# Kotlin Analysis Port Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Port the `powerkettle` Python analysis to a pure Kotlin/JVM module that reproduces the Python results on simulated sessions, with a desktop command line and an early speed-check APK for the lifter's Pixel.

**Architecture:** A Gradle build in `android/` with three modules: `:analysis` (pure Kotlin/JVM library, no Android dependency), `:cli` (desktop `info` / `analyse` command line on `:analysis`) and `:bench` (a one-screen Android app that times the analysis on the phone). Part 3 of the design adds `:app` to the same build. The Python package is the test oracle: a script runs it on deterministic simulated sessions and writes inputs and expected outputs, stage by stage; the Kotlin tests must reproduce them. The Python tests are ported module by module alongside.

**Tech Stack:** Kotlin (JVM toolchain 17), Gradle 8.14 with the wrapper committed, JUnit 5 + kotlin.test, kotlinx-serialization-json, Android Gradle Plugin (`:bench` only), Python 3.11+ with numpy (oracle generation only).

**Spec:** `docs/superpowers/specs/2026-12-13-android-app-design.md` (part 1 of §8; §7 is the analysis port). The analysis method itself is specified in `docs/superpowers/specs/2026-10-14-power-kettle-design.md` §5–7 and `docs/superpowers/decisions/2026-10-14-m1-m2-rulings.md`; the Python source is the reference for every detail.

## Global Constraints

- `:analysis` is pure Kotlin/JVM: no Android dependency. Runtime dependencies: the Kotlin standard library and kotlinx-serialization-json only. "numpy-style array code becomes plain Kotlin arrays/loops; no heavy numeric dependency".
- Package `org.powerkettle.analysis` (sub-packages allowed: `.bench`). One Kotlin file per Python module (`orientation.py` → `Orientation.kt`), top-level functions, Python `snake_case` → Kotlin `camelCase`, dataclasses → `data class`, module constants keep their Python names in `UPPER_SNAKE_CASE`. Every constant and threshold value is copied unchanged from the Python source ("Thresholds stay as they are").
- Numerics follow numpy semantics exactly: float64 (`Double`), NaN propagation as numpy, `std` with ddof=0, integer rounding as Python's `round` (half to even) and `int()` (truncation) where the Python uses them. Samples are rows; an `(N, k)` array is a `Mat` (Task 4).
- Units SI throughout, as in Python.
- The Python package `powerkettle/` is **not changed**, except the simulator option of Task 15 (`sim_motion.py` / `simulate.py` are fixture generators, not analysis). The Python tests keep passing.
- Oracle tolerances (all oracle comparisons, unless a task says otherwise): integers, booleans, strings, anchor indices and kinds, rep kinds, hands and flags **exact**; floating-point values `|k − p| ≤ 1e-9 + 1e-6·|p|`; quaternions compared up to sign (q and −q are equal); NaN equals NaN. The `algorithm_version` field is not compared.
- `ALGORITHM_VERSION = "1"` for the faithful port; Task 15 sets it to `"2"`.
- Android (`:bench`): minSdk 31 ("Android 12 or later ... is a sensible floor"); compileSdk and targetSdk = the newest stable API level the chosen Android Gradle Plugin supports ("targets the newest stable Android SDK"). Debug-signed APK (installed by hand).
- Speed targets (spec §7.3): "live update well under 100 ms, batch of a 30-minute session under about 10 s", on the lifter's Pixel 10 Pro.
- Commit messages follow the repository's style (`area: what changed`), with the session's attribution lines.

## Review Focus

1. **A `.pkraw` cut off in the middle of a record** (the app appends live; a crash leaves a partial last record): reading must keep every complete record when asked to (`allowTruncatedTail = true`), and still reject it by default as Python does. Test in Task 3.
2. **Tiny or empty input**: a run of 0, 1 or 10 samples, or a recording with statuses but no IMU packets, must give `CalibrationError` / an empty recording, never an index or arithmetic exception. Tests in Tasks 3, 5 and 13.
3. **Duplicate and overlapping packets fed to the live analyser** (a Bluetooth retransmit, and soon the box's `resume` rewind): already-received rows are dropped, never doubled. Test in Task 14.
4. **Eigenvector sign** in the stretch motion axis (`np.linalg.eigh` returns either sign; a Kotlin closed form may return the other): the forward after the sign decision must match Python; before the decision only up to sign. Test in Task 9.
5. **A whole 30-minute session in memory on the phone**: the batch analysis must not allocate per-sample objects (rows live in primitive arrays); the bench in Task 7 / 13 runs a tiled 30-minute session and fails loudly on `OutOfMemoryError`.

---

## File map

```
android/
  settings.gradle.kts, build.gradle.kts, gradle.properties, gradlew, gradlew.bat, gradle/wrapper/*
  analysis/build.gradle.kts
  analysis/src/main/kotlin/org/powerkettle/analysis/
    Protocol.kt  RawLog.kt  Mat.kt  Num.kt  Quat.kt  Imu.kt  Bell.kt  Calibration.kt
    Orientation.kt  Kinematics.kt  Anchors.kt  Integrate.kt  Classify.kt  Reps.kt  Paths.kt
    Metrics.kt  Pipeline.kt  Summary.kt  Live.kt  Session.kt
    bench/Benchmark.kt
  analysis/src/test/kotlin/org/powerkettle/analysis/
    Oracle.kt  (fixture loader: .npy and JSON readers, tolerance asserts)
    <Module>Test.kt per ported Python test file, <Module>OracleTest.kt per stage
  cli/build.gradle.kts
  cli/src/main/kotlin/org/powerkettle/cli/Main.kt
  cli/src/test/kotlin/org/powerkettle/cli/MainTest.kt
  bench/build.gradle.kts
  bench/src/main/AndroidManifest.xml
  bench/src/main/kotlin/org/powerkettle/bench/BenchActivity.kt
tests/oracle/make_oracle.py        (Python: writes the fixtures)
tests/oracle/scenarios.py          (Python: the scenario list)
.github/workflows/ci.yml           (new jobs: kotlin, bench-apk)
app/test/crosslang.test.mjs        (adds the Kotlin protocol constants to the tripwire)
README.md                          (which analysis is current; how to run the CLI)
```

---

### Task 1: Gradle build and the wire protocol

**Files:**
- Create: `android/settings.gradle.kts`, `android/build.gradle.kts`, `android/gradle.properties`, Gradle wrapper (`gradle wrapper --gradle-version 8.14.3` run in `android/`), `android/analysis/build.gradle.kts`, `android/.gitignore` (`build/`, `.gradle/`, `local.properties`)
- Create: `android/analysis/src/main/kotlin/org/powerkettle/analysis/Protocol.kt`
- Test: `android/analysis/src/test/kotlin/org/powerkettle/analysis/ProtocolTest.kt`
- Modify: `.github/workflows/ci.yml` (job `kotlin`), `app/test/crosslang.test.mjs`

**Interfaces:**
- Produces:
  - `const val SERVICE_UUID, IMU_UUID, CONTROL_UUID, STATUS_UUID: String`, `MAX_SAMPLES_PER_PACKET = 19`, `STATUS_VERSION = 1`, `VALID_ODR_HZ`, `VALID_ACC_RANGE_G`, `VALID_GYRO_RANGE_DPS: List<Int>`
  - `class ImuPacket(val seq: Int, val firstIndex: Long, val flags: Int, val samples: ShortArray)` (`samples` row-major n×6: ax ay az gx gy gz), `val n: Int`
  - `data class Status(version: Int, flags: Int, batteryMv: Int, odrHz: Int, accRangeG: Int, gyroRangeDps: Int, tempRaw: Int, droppedSamples: Long, sampleIndex: Long, timeUs: Long)` with `val temperatureC: Double`
  - `fun decodeImuPacket(b: ByteArray): ImuPacket`, `fun decodeStatus(b: ByteArray): Status` (both throw `IllegalArgumentException` with the Python messages' meaning)
  - `sealed interface Command { object Start; object Stop; object Ping; data class SetConfig(odrHz: Int, accRangeG: Int, gyroRangeDps: Int) }`, `fun encodeCommand(c: Command): ByteArray`

- [ ] **Step 1: Write the build files.** Root `settings.gradle.kts` includes `:analysis` only for now (`:cli` and `:bench` are added by their tasks). `:analysis` applies `kotlin("jvm")` and `kotlin("plugin.serialization")`, `jvmToolchain(17)`, depends on `org.jetbrains.kotlinx:kotlinx-serialization-json`, tests on `kotlin("test")` + JUnit 5 (`useJUnitPlatform()`).
- [ ] **Step 2: Write `ProtocolTest`** porting every test of `tests/test_protocol.py`, with the golden packets `IMU_GOLDEN` and `STATUS_GOLDEN` hex strings copied from it; e.g. `decodeImuPacket(IMU_GOLDEN)` gives `seq == 0x1234`, `firstIndex == 1000`, `n == 2`, `flags == 1`, first sample `(1, 2, 3, 4, 5, 6)`; `encodeCommand(Command.Start)` equals the bytes `encode_command("start")` produces.
- [ ] **Step 3: Run `./gradlew :analysis:test` in `android/`.** Expected: FAIL (unresolved references).
- [ ] **Step 4: Implement `Protocol.kt`** (little-endian via `ByteBuffer.order(LITTLE_ENDIAN)`).
- [ ] **Step 5: Run `./gradlew :analysis:test`.** Expected: PASS.
- [ ] **Step 6: Extend `app/test/crosslang.test.mjs`** so the Kotlin `Protocol.kt` constants (the four UUIDs, `MAX_SAMPLES_PER_PACKET`, `STATUS_VERSION`, the valid ODR/range lists) and `ProtocolTest.kt`'s golden hex strings are compared with the JS values, in the file's existing `find(source, pattern, what)` style. Run `cd app && npm test`. Expected: PASS.
- [ ] **Step 7: Add CI job `kotlin`** in `.github/workflows/ci.yml`: checkout, `actions/setup-java@v4` (temurin 17), `actions/setup-python@v5` (3.12) + `pip install numpy`, `gradle/actions/setup-gradle@v4`, `./gradlew :analysis:test` with `working-directory: android`. (Python is needed from Task 2 on.)
- [ ] **Step 8: Commit** (`kotlin: Gradle build in android/, wire protocol ported`).

### Task 2: The Python oracle and the fixture loader

**Files:**
- Create: `tests/oracle/scenarios.py`, `tests/oracle/make_oracle.py`
- Create: `android/analysis/src/test/kotlin/org/powerkettle/analysis/Oracle.kt`, `OracleSmokeTest.kt`
- Modify: `android/analysis/build.gradle.kts` (task `generateOracle`)

**Interfaces:**
- Produces (Python): `python tests/oracle/make_oracle.py OUT_DIR` writes, for every scenario, `OUT_DIR/<name>/` with:
  - `run.pkraw`: the simulated run as a recording, written as `notebooks/make_validate_notebook.py`'s `make_demo` does (1 Hz status records with the streaming flag, 19-sample IMU packets, markers); move that writer into `make_oracle.py` as `write_pkraw(path, run, markers)`.
  - `recording.json`: `{"runs": [{"n", "first_index", "rate_hz", "rate_estimated", "acc_range_g", "gyro_range_dps", "gaps": [[a, b]], "n_statuses"}], "markers": [[ms, text]], "events": [[ms, {...}]]}` from `to_recording(read_rawlog(run.pkraw))`.
  - `imu/{t,acc,gyro,valid,saturated}.npy` from `scale_run` of that run.
  - `calibration.json`: `calibrate_run(imu, bell, CalibrationConfig(), None)` as `{"gyro_bias", "up_s", "out_s", "lever_arm_s", "q0", "still": [start, stop], "g_measured", "warnings"}`, or `{"error": message}` on `CalibrationError`.
  - `stages/`: the chain of `tests/sim_pipeline.run_stages` on the run's own data (`scale_run`, `calibrate`, `estimate_orientation(..., return_bias=True)`, `com_acceleration`, `detect_anchors_and_forwards`, `segment_velocity` / `segment_position` on the raw anchors, `refine_rests`, again on the refined anchors, `power`): `q.npy bias.npy a_com.npy omega_w.npy alpha_w.npy f_norm.npy v.npy pos.npy P.npy` (final), `raw_anchors.json` and `anchors.json` (`[[i0, i1, kind]]`), `stretches.json` (`[{"s0", "s1", "hint", "forward"}]`).
  - `motion/`: `motion_stages(imu, calib, bell, AnalysisConfig())` after `calibrate_run`: the same arrays plus `suspect.npy`, and `anchors.json`.
  - `result.json`: `analyse_run(run).summary()`; `paths.json`: each rep's `path` (`[[x, z]]`, full precision); or `{"error": ...}`.
  - `live_events.json`: `[[last_index_fed, event]]` from feeding the run in 19-sample packets as `tests/test_live.feed_all` does; `live_finish.json`: `finish().summary()`.
  - `truth.json`: the simulator's `Truth.reps` (`i_low, i_top, i_top_end, i_end, kind, hand, power_w, apex_m`) and `sets`.
  - `info.txt`: `python -m powerkettle info run.pkraw` output; `analyse.txt`: `python -m powerkettle analyse run.pkraw` output.
  - Booleans are written as `uint8` `.npy`; floats as `<f8`; integer arrays as `<i8`.
- Scenarios (`tests/oracle/scenarios.py`, each a `(moves, SimConfig, post)` where `post` edits the run, e.g. removes samples):
  - `swings`: `[Rest(3), Swing(10), Rest(4)]`
  - `snatch_lr`: `[Rest(3), Snatch(8, "L"), Rest(6), Snatch(8, "R"), Hold(3), Rest(4)]`
  - `mixed_demo`: the notebook demo's moves (`Rest(6), TableLift(0.74), Rest(6), Swing(10), Rest(10), Snatch(8, "L"), Rest(10), Snatch(8, "R"), Hold(5), Rest(6)`)
  - `partial`: `[Rest(3), Swing(6), Rest(4), PartialRep(), Rest(4)]`
  - `gap_bridged`: `snatch_lr` with 0.1 s of samples removed from the middle of the fourth L rep's pull (bridged by interpolation)
  - `gap_pull`: `snatch_lr` with 0.4 s removed from the middle of the fourth L rep's pull (unbridged: the known M3 bug)
  - `clock_scale`: `[Rest(3), Swing(6), Rest(4), Snatch(6, "R"), Rest(4)]` with `SimConfig(clock_error=-0.01, acc_scale=1.03, mount_angle_deg=120, seed=5)`
  - `no_still`: `snatch_lr` cropped (`simulate.crop`) to start mid-set
  - `put_down`: added by Task 15
- Produces (Kotlin test source): `object Oracle { val dir: File; fun scenarios(): List<String>; fun npy(scenario: String, path: String): NpyArray; fun json(scenario: String, path: String): JsonElement; fun assertClose(expected: Double, actual: Double, what: String); fun assertMatClose(expected: NpyArray, actual: Mat, what: String, quaternion: Boolean = false) }`; `class NpyArray(val shape: IntArray, val doubles: DoubleArray)` (bool and int arrays read into `doubles`). `Mat` comes from Task 4; until then `assertMatClose` is added in Task 4.

- [ ] **Step 1: Write `scenarios.py` and `make_oracle.py`** as specified. The script is deterministic (same bytes on every run) and takes ~a minute at most.
- [ ] **Step 2: Run `PYTHONPATH=. python tests/oracle/make_oracle.py /tmp/oracle` twice and compare** (`diff -r`). Expected: identical; every scenario directory holds every file listed (`no_still`: `calibration.json`, `result.json` hold `error`, and no `stages/`, `motion/`).
- [ ] **Step 3: Add Gradle task `generateOracle`** (`Exec`, working dir = repo root, `python3 tests/oracle/make_oracle.py <analysis build dir>/oracle`, environment `PYTHONPATH=<repo root>`, inputs `powerkettle/**` and `tests/oracle/**`, `tests/sim_pipeline.py`, `tests/test_live.py`; output the directory). `test` depends on it and gets `systemProperty("oracle.dir", ...)`.
- [ ] **Step 4: Write `OracleSmokeTest`**: `Oracle.scenarios()` contains the eight names; `Oracle.npy("swings", "imu/acc.npy").shape` is `[N, 3]` with `N` equal to `recording.json`'s `runs[0].n`; reading the `uint8` valid array gives only 0.0 and 1.0.
- [ ] **Step 5: Run `./gradlew :analysis:test`.** Expected: FAIL until `Oracle.kt` exists, then PASS after implementing the `.npy` reader (format version 1.0 header, little-endian `<f8`, `<i8`, `|u1`, C order) and JSON loading.
- [ ] **Step 6: Commit** (`kotlin: Python oracle fixtures and their loader`).

### Task 3: Raw logs and recordings

**Files:**
- Create: `android/analysis/src/main/kotlin/org/powerkettle/analysis/RawLog.kt`
- Test: `RawLogTest.kt` (port of `tests/test_rawlog.py`), `RecordingOracleTest.kt`

**Interfaces:**
- Consumes: Task 1 `ImuPacket`, `Status`, decoders.
- Produces:
  - `const val MAGIC` (bytes `"PKRAW1\n"`), `REC_IMU = 1, REC_STATUS = 2, REC_MARKER = 3, REC_EVENT = 4`, `DEFAULT_ACC_RANGE_G = 16`, `DEFAULT_GYRO_RANGE_DPS = 2000`, `DEFAULT_ODR_HZ = 400`, `MIN_RATE_SPAN_S = 5.0`, `RING_TOLERANCE_SAMPLES = 1600`
  - `class RawRecord(val type: Int, val phoneMs: Double, val payload: ByteArray)` (value equality on all three)
  - `class RawLog(val meta: JsonObject, val records: List<RawRecord>, val truncatedTailBytes: Int = 0)`
  - `fun readRawLog(bytes: ByteArray, allowTruncatedTail: Boolean = false): RawLog`, `fun writeRawLog(meta: JsonObject, records: List<RawRecord>): ByteArray`
  - `class Run(val sampleIndex: LongArray, val raw: ShortArray /* n×6 */, val gaps: List<Pair<Long, Long>>, val statuses: List<Status>, val rateHz: Double, val accRangeG: Int, val gyroRangeDps: Int, val rateEstimated: Boolean = false, val packetTimes: Array<DoubleArray> /* (ms, firstIndex) per packet */ = emptyArray())`, `val n: Int`
  - `class Recording(val runs: List<Run>, val markers: List<Pair<Double, String>>, val events: List<Pair<Double, JsonObject>>, val meta: JsonObject)`
  - `fun estimateRate(statuses: List<Status>, nominalHz: Double): Double`, `fun toRecording(log: RawLog): Recording`

- [ ] **Step 1: Port every test of `tests/test_rawlog.py`** into `RawLogTest` (same names in camelCase, same assertions).
- [ ] **Step 2: Add the Review Focus tests:** `truncatedTailIsKeptWhenAllowed` (a log of 3 records with the last cut 5 bytes short: default throws `IllegalArgumentException("truncated .pkraw: record payload cut short")`-equivalent; with `allowTruncatedTail = true` returns 2 records and `truncatedTailBytes` equal to the bytes after them, also for a cut inside a record header); `statusesWithoutPacketsGiveNoRuns` (only status records: `toRecording(...).runs` is empty).
- [ ] **Step 3: Write `RecordingOracleTest`**: for every scenario, `toRecording(readRawLog(run.pkraw))` matches `recording.json` (run count; per run `n`, first index, `rateHz`, `rateEstimated`, ranges, gaps, status count; markers; events), and `writeRawLog(log.meta, log.records)` reproduces the file byte for byte; `tests/fixtures/golden.pkraw` reads to the four records `make_golden.py` lists.
- [ ] **Step 4: Run `./gradlew :analysis:test`.** Expected: FAIL.
- [ ] **Step 5: Implement `RawLog.kt`** as `rawlog.py` (the `_RunBuilder` logic, `_fit_rate` least-squares line, the status screen and range check). Meta JSON written compactly (`{"a":1}` without spaces, as `json.dumps(separators=(",", ":"))`, keys in insertion order) so written files match Python's byte for byte.
- [ ] **Step 6: Run `./gradlew :analysis:test`.** Expected: PASS.
- [ ] **Step 7: Commit** (`kotlin: .pkraw reader and writer, recordings`).

### Task 4: Arrays, numerics, quaternions and scaling

**Files:**
- Create: `Mat.kt`, `Num.kt`, `Quat.kt`, `Imu.kt` (in `org/powerkettle/analysis/`)
- Test: `QuatTest.kt` (port of `tests/test_quat.py`), `ImuTest.kt` (port of `tests/test_imu.py`), `NumTest.kt`, `ImuOracleTest.kt`
- Modify: `Oracle.kt` (`assertMatClose`)

**Interfaces:**
- Produces:
  - `class Mat(val rows: Int, val cols: Int, val data: DoubleArray = DoubleArray(rows * cols))`: `operator fun get(i: Int, j: Int)`, `operator fun set(i: Int, j: Int, v: Double)`, `fun row(i: Int): DoubleArray`, `fun setRow(i: Int, v: DoubleArray)`, `fun slice(from: Int, until: Int): Mat`, `fun copy(): Mat`, `companion fun nan(rows: Int, cols: Int): Mat`. Vectors are `DoubleArray(3)`, quaternions `DoubleArray(4)` (w, x, y, z as in `quat.py`), quaternion series `Mat(n, 4)`.
  - `Num.kt`: the numpy pieces the analysis uses, each matching numpy on the tests: `polyfitLine(x: DoubleArray, y: DoubleArray): Pair<Double, Double>` (slope, intercept), `hanning(n: Int): DoubleArray`, `bandPower(resid: DoubleArray, fs: Double, lo: Double, hi: Double): Double` (sum of |rfft bin|² over the band's bins, computed by a direct DFT of only those bins), `eigh2(a: Double, b: Double, d: Double): Pair<DoubleArray, Array<DoubleArray>>` (symmetric 2×2, ascending eigenvalues, unit eigenvectors as columns), `pinvRow1Vandermonde(m: DoubleArray, order: Int): DoubleArray` (row 1 of `pinv(vander(m, order+1, increasing))`, for `_derivative_coeffs`), `movingMean`, `slidingMax`, `cumsum`, `searchsortedRight`, `nanmean`. Add further helpers here as later tasks need them, each with a `NumTest` case checked against a value computed with numpy (put the numpy one-liner in a comment).
  - `object Quat` with the functions of `quat.py` for single quaternions and for `Mat` series: `mul`, `conj`, `normalize`, `rotate`, `fromAxisAngle`, `fromTwoVectors`, `toMatrix`, `angleBetween`, `integrate`.
  - `const val G = 9.80665`, `GAP_GUARD_SAMPLES = 2`; `class ImuData(val t: DoubleArray, val acc: Mat, val gyro: Mat, val valid: BooleanArray, val saturated: BooleanArray, val fs: Double, val firstIndex: Long)`, `fun scaleRun(run: Run): ImuData`

- [ ] **Step 1: Port `tests/test_quat.py` and `tests/test_imu.py`; write `NumTest`** (polyfit on a known line, `hanning(5)` = `[0, .5, 1, .5, 0]`, `bandPower` equal to the numpy rfft sum for a 1000-sample sine plus noise, `eigh2` on `[[2,1],[1,2]]` → eigenvalues `[1, 3]`, the Savitzky-Golay row for half 5 order 3 equal to numpy's).
- [ ] **Step 2: Write `ImuOracleTest`**: `scaleRun` of every scenario's run equals `imu/*.npy`.
- [ ] **Step 3: Run `./gradlew :analysis:test`.** Expected: FAIL.
- [ ] **Step 4: Implement** `Mat.kt`, `Num.kt`, `Quat.kt`, `Imu.kt`.
- [ ] **Step 5: Run `./gradlew :analysis:test`.** Expected: PASS.
- [ ] **Step 6: Commit** (`kotlin: arrays, numerics, quaternions, IMU scaling`).

### Task 5: Bell model and calibration

**Files:**
- Create: `Bell.kt`, `Calibration.kt`
- Test: `BellTest.kt`, `CalibrationTest.kt` (ports), `CalibrationOracleTest.kt`

**Interfaces:**
- Consumes: Task 4 `ImuData`, `Mat`, `Quat`, `Num`.
- Produces:
  - `data class BellProfile(massKg = 32.0, circumferenceCm = 63.0, bottomFlatDiamCm = 12.0, sideFlatDiamCm = 10.0, handleClearanceCm = 9.0, handleTubeCircumferenceCm = 13.0, handleLengthCm = 44.0, handleBarCm = 16.0, deviceThicknessCm = 1.0)` validating in `init` as `__post_init__` (throws `IllegalArgumentException` with the same meaning); `fun toMap(): Map<String, Double>` and `companion fun fromMap(d: Map<String, Double>)` keyed by the **Python field names** (`mass_kg`, ...) so stored profiles stay compatible; `ballRadiusM`, `sideFlatDistanceM`, `comOffsetM`, `modelMassKg`, `leverArmBellM(b): DoubleArray`.
  - `class CalibrationError(message: String) : IllegalArgumentException(message)`
  - `data class CalibrationConfig(stillSeconds = 2.0, gyroStillMax = 0.05, accStillTol = 0.03, gTolerance = 0.02, normalAxis = 2, normalSign = 1)`
  - `data class Calibration(val gyroBias: DoubleArray, val upS: DoubleArray, val outS: DoubleArray, val leverArmS: DoubleArray, val q0: DoubleArray, val still: IntRange, val gMeasured: Double, val warnings: List<String> = emptyList())`
  - `fun findStillWindow(imu: ImuData, cfg: CalibrationConfig = CalibrationConfig()): IntRange`, `fun calibrate(imu: ImuData, bell: BellProfile, cfg: CalibrationConfig = CalibrationConfig(), window: IntRange? = null): Calibration`, `fun withMounting(calib: Calibration, prior: Calibration): Calibration`, `fun seededFromPrior(imu: ImuData, prior: Calibration, static: BooleanArray): Calibration`, `fun correctAccScale(imu: ImuData, calib: Calibration): ImuData`. (Python's `slice` becomes an `IntRange`, inclusive end = `stop - 1`; the oracle's `still: [start, stop]` maps to `start..stop-1`.) Where Python raises `CalibrationError`, Kotlin throws it with the same message text.

- [ ] **Step 1: Port `tests/test_bell.py` and `tests/test_calibration.py`.** Add `tinyRunsThrowCalibrationError`: `calibrate` on `scaleRun` of a 0-, 1- and 10-sample run throws `CalibrationError` (Review Focus 2).
- [ ] **Step 2: Write `CalibrationOracleTest`**: for every scenario, `scaleRun` → `calibrate` → `correctAccScale` (the `calibrate_run` path without prior) equals `calibration.json` (`no_still`: `CalibrationError` with the same message).
- [ ] **Step 3: Run tests.** Expected: FAIL.
- [ ] **Step 4: Implement `Bell.kt` and `Calibration.kt`.**
- [ ] **Step 5: Run `./gradlew :analysis:test`.** Expected: PASS.
- [ ] **Step 6: Commit** (`kotlin: bell model and calibration`).

### Task 6: Orientation

**Files:**
- Create: `Orientation.kt`
- Test: `OrientationTest.kt` (port), `OrientationOracleTest.kt`

**Interfaces:**
- Consumes: Tasks 4–5.
- Produces: `STATIC_HOLD_SECONDS = 0.1`, `GAP_INTERP_MAX_S = 0.25`; `fun staticMask(imu: ImuData, gyroMax: Double = 0.3, accTol: Double = 0.05): BooleanArray`; `fun workingBias(...)`, `fun gapRegions(...)` with the Python parameters; `data class OrientationResult(val q: Mat, val bias: Mat)`; `fun estimateOrientation(imu: ImuData, calib: Calibration, gain: Double = 2.0, biasUpdateMinS: Double = 1.0, biasMaxStd: Double = 0.01, biasMaxJump: Double = 0.03, gapInterpMaxS: Double = GAP_INTERP_MAX_S, resets: Map<Int, DoubleArray>? = null): OrientationResult` (Python's `return_bias` flag is gone: both are always returned); internal `runs(mask): Pair<IntArray, IntArray>` (used by anchors, Task 9).

- [ ] **Step 1: Port `tests/test_orientation.py`.**
- [ ] **Step 2: Write `OrientationOracleTest`**: for every scenario with stages, `estimateOrientation(imu, calibrate(imu, bell))` equals `stages/q.npy` (quaternion tolerance) and `stages/bias.npy`. `gap_bridged` exercises the cubic Hermite bridging, `gap_pull` an unbridged gap.
- [ ] **Step 3: Run tests.** Expected: FAIL.
- [ ] **Step 4: Implement `Orientation.kt`** (port `_static_stretch` vectorised logic as straight loops; it was ~75 % of Python batch time, so keep it allocation-free per sample).
- [ ] **Step 5: Run `./gradlew :analysis:test`.** Expected: PASS.
- [ ] **Step 6: Commit** (`kotlin: orientation`).

### Task 7: Speed check on the phone (first version)

**Files:**
- Create: `android/analysis/src/main/kotlin/org/powerkettle/analysis/bench/Benchmark.kt`, test `BenchmarkTest.kt`
- Create: `android/bench/build.gradle.kts`, `android/bench/src/main/AndroidManifest.xml`, `android/bench/src/main/kotlin/org/powerkettle/bench/BenchActivity.kt`
- Modify: `android/settings.gradle.kts` (include `:bench`), `android/build.gradle.kts` (AGP plugin declared `apply false`), `.github/workflows/ci.yml` (job `bench-apk`)

**Interfaces:**
- Consumes: Tasks 3–6.
- Produces:
  - `object Benchmark { fun tile(run: Run, minutes: Double): Run; fun batch(run: Run, bell: BellProfile = BellProfile()): List<StageTiming>; fun report(timings: List<StageTiming>, extra: String = ""): String }`, `data class StageTiming(val stage: String, val ms: Double)`. `tile` repeats the run's samples with continuous indices (no gaps) until `minutes` of samples at `rateHz`. In this task `batch` times `scaleRun`, `calibrate`, `correctAccScale`, `estimateOrientation` and a total; Task 13 replaces it with the pipeline's stages and Task 14 adds the live analyser.
  - `:bench`: application id `org.powerkettle.bench`, one activity, no Compose (plain `TextView` + `Button`s): "Run batch (30 min)" and "Copy results". It loads `assets/clip.pkraw` (copied at build time from `:analysis`'s `generateOracle` output `mixed_demo/run.pkraw`), tiles it to 30 minutes, runs `Benchmark.batch` on a background thread, and shows `Benchmark.report` (device model, Android version, per-stage ms).

- [ ] **Step 1: Write `BenchmarkTest`**: `tile` of the `swings` run to 1 minute has exactly `ceil(60·rateHz)` rows with strictly consecutive indices, and `batch` on it returns the five stage names in order with positive times; `report` contains each stage name.
- [ ] **Step 2: Run tests.** Expected: FAIL.
- [ ] **Step 3: Implement `Benchmark.kt`.**
- [ ] **Step 4: Run `./gradlew :analysis:test`.** Expected: PASS. Also run `batch` on a 30-minute tile in the test with `@Tag("slow")` excluded by default, and print the JVM timings in the commit message body.
- [ ] **Step 5: Create the `:bench` module** (AGP application, Kotlin Android, minSdk 31, depends on `project(":analysis")`, a `copyClip` task feeding `src/main/assets` from the oracle output, `assembleDebug` depends on it).
- [ ] **Step 6: Build it.** Run `./gradlew :bench:assembleDebug` (needs an Android SDK: install the command-line tools and `platforms;android-<compileSdk>` `build-tools` with `sdkmanager` if absent; `ANDROID_HOME` set). Expected: `android/bench/build/outputs/apk/debug/bench-debug.apk` exists.
- [ ] **Step 7: Add CI job `bench-apk`**: Java 17, Python 3.12 + numpy, `./gradlew :bench:assembleDebug`, upload artifact `powerkettle-bench-apk` with the APK (GitHub's Ubuntu runners have the Android SDK; `ANDROID_HOME` is set).
- [ ] **Step 8: Commit** (`kotlin: speed-check app for the phone, first stages`).
- [ ] **Step 9: Write the lifter's instructions** in `android/bench/README.md` (download the `powerkettle-bench-apk` artifact from the latest CI run on GitHub, unzip, open the `.apk` on the Pixel, allow installing from this source, tap "Run batch", "Copy results", paste them into the conversation) and commit them. The lifter's numbers are recorded in the decisions file when they come back; the plan does not wait for them.

### Task 8: COM kinematics

**Files:**
- Create: `Kinematics.kt`
- Test: `KinematicsTest.kt` (port), `KinematicsOracleTest.kt`

**Interfaces:**
- Consumes: Tasks 4–6.
- Produces: `data class Kinematics(val aCom: Mat, val omegaW: Mat, val alphaW: Mat, val fNorm: DoubleArray)`; `fun savgolDerivative(x: Mat, dt: Double, window: Int = 11, order: Int = 3): Mat`; `fun comAcceleration(imu: ImuData, quats: Mat, calib: Calibration, gyroBias: Mat? = null): Kinematics`.

- [ ] **Step 1: Port `tests/test_kinematics.py`.**
- [ ] **Step 2: Write `KinematicsOracleTest`**: with the oracle's own `stages/q.npy` and `stages/bias.npy` as input (so this stage is checked alone), `comAcceleration` equals `stages/a_com.npy`, `omega_w.npy`, `alpha_w.npy`, `f_norm.npy`.
- [ ] **Step 3: Run tests.** Expected: FAIL.
- [ ] **Step 4: Implement `Kinematics.kt`.**
- [ ] **Step 5: Run `./gradlew :analysis:test`.** Expected: PASS.
- [ ] **Step 6: Commit** (`kotlin: COM kinematics`).

### Task 9: Anchors

**Files:**
- Create: `Anchors.kt`
- Test: `AnchorsTest.kt` (port), `AnchorsOracleTest.kt`

**Interfaces:**
- Consumes: Tasks 4–8 (`runs` from Task 6).
- Produces: constants of `anchors.py`; `data class AnchorConfig(prominenceDeg = 30.0, lowMinFG = 1.3, staticMinS = 0.08, restMinS = 2.0, tremorBand: Pair<Double, Double> = 4.0 to 12.0, tremorRmsMax = 0.02, floorMaxHeightM = 0.8, forwardUprightMaxDeg = 20.0)`; `enum class AnchorKind(val label: String) { LOW("low"), TOP_SWING("top_swing"), TOP_LOCKOUT("top_lockout"), REST("rest") }`; `data class Anchor(val i0: Int, val i1: Int, val kind: AnchorKind) : Comparable<Anchor>` (ordered by `i0`, `i1`, kind label, as the Python dataclass ordering); `class StretchMotion(val uu: DoubleArray /* 2×2 row-major */, val moving: Int, val signRef: DoubleArray?)`; `class Stretch(val s0: Int, val s1: Int, val hint: DoubleArray, val forward: DoubleArray, val motion: StretchMotion)`; `fun tremorRms(acc: Mat, fs: Double, band: Pair<Double, Double>): Double`; `fun sagittalTilt(quats: Mat, calib: Calibration, forwardW: DoubleArray): DoubleArray`; `fun restForward(...)`, `fun motionSums(...)`, `fun motionForward(...)`, `fun stretchForwards(...)`, `fun setForwards(quats, calib, anchors, cfg, imu, kin): List<DoubleArray>`, `fun staticWindows(imu: ImuData, cfg: AnchorConfig): Pair<List<IntRange>, List<IntRange>>`, `fun detectAnchors(imu, quats, kin, calib, cfg = AnchorConfig(), forward0: DoubleArray? = null): List<Anchor>`, `fun detectAnchorsAndForwards(imu, quats, kin, calib, cfg = AnchorConfig(), forward0: DoubleArray? = null, motion0: StretchMotion? = null): Pair<List<Anchor>, List<Stretch>>`, `fun refineRests(anchors: List<Anchor>, pos: Mat, cfg: AnchorConfig): List<Anchor>` (parameter types as in Python, `np.ndarray` → `Mat` / `DoubleArray` / `BooleanArray`).

- [ ] **Step 1: Port `tests/test_anchors.py`.** Add `eigenvectorSignDoesNotChangeTheForward` (Review Focus 4): `motionForward` on a stretch whose `uu` is given with the principal axis flipped in sign gives the same forward once the motion decides the sign, and the same up to sign when `signRef` is null.
- [ ] **Step 2: Write `AnchorsOracleTest`**: with the oracle's `stages/q.npy`, `bias.npy` and the Task 8 kinematics, `detectAnchorsAndForwards` gives exactly `stages/raw_anchors.json` and the forwards of `stages/stretches.json` (hint and forward within tolerance). (`refineRests` needs the raw-anchor position from Task 10; its oracle check is in Task 10.)
- [ ] **Step 3: Run tests.** Expected: FAIL.
- [ ] **Step 4: Implement `Anchors.kt`** (`np.linalg.eigh` on the 2×2 `uu` → `eigh2`; tremor band power → `bandPower`).
- [ ] **Step 5: Run `./gradlew :analysis:test`.** Expected: PASS.
- [ ] **Step 6: Commit** (`kotlin: anchors`).

### Task 10: Integration: velocity, position, power

**Files:**
- Create: `Integrate.kt`
- Test: `IntegrateTest.kt` (port), `IntegrateOracleTest.kt`

**Interfaces:**
- Consumes: Tasks 4, 9.
- Produces: `REST_EDGE_S = 0.2`; `fun restCore(a: Anchor, fs: Double): Pair<Int, Int>`; `fun segmentVelocity(aCom: Mat, t: DoubleArray, anchors: List<Anchor>): Mat`; `fun segmentPosition(v: Mat, t: DoubleArray, anchors: List<Anchor>): Mat`; `fun anchoredMeanAcceleration(...)` (Python parameters); `fun power(aCom: Mat, v: Mat, massKg: Double): DoubleArray`; `fun concentricPower(P: DoubleArray, t: DoubleArray, iLow: Int, iTop: Int): Double`.

- [ ] **Step 1: Port `tests/test_integrate.py`.** (`tests/test_physics.py` needs the pipeline: Task 13.)
- [ ] **Step 2: Write `IntegrateOracleTest`**: the full stage chain of `stages/` run in Kotlin from the scenario's run (Tasks 4–9 plus this task) equals every `stages/*.npy` and `stages/anchors.json` (this checks `refineRests`).
- [ ] **Step 3: Run tests.** Expected: FAIL.
- [ ] **Step 4: Implement `Integrate.kt`.**
- [ ] **Step 5: Run `./gradlew :analysis:test`.** Expected: PASS.
- [ ] **Step 6: Commit** (`kotlin: velocity, position and power`).

### Task 11: Classification, reps and paths

**Files:**
- Create: `Classify.kt`, `Reps.kt`, `Paths.kt`
- Test: `ClassifyTest.kt`, `RepsTest.kt`, `PathsTest.kt` (ports)

**Interfaces:**
- Consumes: Tasks 4–10.
- Produces:
  - `data class ClassifierConfig(snatchMinApexM = 1.25, snatchMaxTopTiltDeg = 60.0, snatchMinStaticS = 0.1, swingMinApexM = 0.5, swingMaxApexM = 1.3, swingTopTiltDeg: Pair<Double, Double> = 60.0 to 130.0, handMinTwistDeg = 90.0, rightHandTwistSign = 1, lowConf = 0.2)`; `data class Classification(val kind: String, val hand: String, val confidence: Double)`; `fun worldZRotation(quats: Mat): Double`; `fun repFeatures(seg: RepSegment, quats: Mat, calib: Calibration, pos: Mat, ...): Map<String, Double>` (Python parameters; feature keys identical to Python's); `fun classify(features: Map<String, Double>, cfg: ClassifierConfig = ClassifierConfig()): Classification`.
  - `data class RepSegment(val iLow: Int, val iTop: Int, val iTopEnd: Int, val iEnd: Int)`; `class Rep(val iLow: Int, val iTop: Int, val iTopEnd: Int, val iEnd: Int, var kind: String, var hand: String, val confidence: Double, val features: Map<String, Double>, val flags: MutableSet<String>, val powerW: Double, val peakPowerW: Double, val peakVelocityMs: Double, val workConJ: Double, val workEccJ: Double, val apexM: Double, val conDurationS: Double, val cycleS: Double, var path: Mat? = null)`; `class SetResult(val reps: List<Rep>, val iStart: Int, val iEnd: Int, val tStart: Double, val tEnd: Double, val restBeforeS: Double)`; `PEAK_SMOOTH_S`, `PLAUSIBLE_APEX_M`, `PLAUSIBLE_SPEED_MS`; `fun segmentReps(anchors: List<Anchor>, nSamples: Int): List<RepSegment>`; `fun segmentSets(anchors: List<Anchor>): List<Pair<Int, Int>>`; `fun movingAverage(x: DoubleArray, k: Int): DoubleArray`; `fun repMetrics(...)`; `fun buildSets(anchors: List<Anchor>, imu: ImuData, quats: Mat, calib: Calibration, v: Mat, pos: Mat, P: DoubleArray, cfg: ClassifierConfig = ClassifierConfig(), suspect: BooleanArray? = null): List<SetResult>`.
  - `MIN_MOVING_SAMPLES = 50`, `MOVING_SPEED_MS = 0.1`; `fun athleteForward(v: Mat, set: IntRange, hintW: DoubleArray): DoubleArray`; `fun repPath(pos: Mat, seg: RepSegment, forwardW: DoubleArray, fs: Double): Mat` (n×2: x, z).

- [ ] **Step 1: Port `tests/test_classify.py`, `tests/test_reps.py`, `tests/test_paths.py`.**
- [ ] **Step 2: Run tests.** Expected: FAIL.
- [ ] **Step 3: Implement the three files.**
- [ ] **Step 4: Run `./gradlew :analysis:test`.** Expected: PASS. (Their oracle check is the full result in Task 13.)
- [ ] **Step 5: Commit** (`kotlin: classification, reps and rep paths`).

### Task 12: Metrics

**Files:**
- Create: `Metrics.kt`
- Test: `MetricsTest.kt` (port of `tests/test_metrics.py`)

**Interfaces:**
- Consumes: Task 11 `Rep`, `SetResult`.
- Produces: `BEST_EFFORT_NS = listOf(1, 3, 5, 10, 20, 50)`, `POWER_KINDS = listOf("snatch", "swing")`; `data class PowerStats(val n: Int, val avg: Double?, val best: Double?, val top3: Double?, val dropoff: Double?, val cv: Double?)` ; `data class SetMetrics(val byKind: Map<String, PowerStats>, val repsByKindHand: Map<String, Int>, val qualifying: Int, val paceRpm: Double?, val workJ: Double)`; `data class SessionMetrics(val repsByKindHand: Map<String, Int>, val workJ: Double, val byKind: Map<String, PowerStats>, val bestEfforts: Map<String, Map<Int, Double>>, val densityW: Double?, val activeS: Double, val restS: Double, val workRestRatio: Double?, val qualifying: Int = 0)`; `fun powerStats(powers: List<Double>): PowerStats`; `fun bestEfforts(powers: List<Double>, ns: List<Int> = BEST_EFFORT_NS): Map<Int, Double>`; `fun setMetrics(s: SetResult, powerFloorW: Double? = null): SetMetrics`; `fun sessionMetrics(sets: List<SetResult>, durationS: Double, powerFloorW: Double? = null): SessionMetrics`.

- [ ] **Step 1: Port `tests/test_metrics.py`.**
- [ ] **Step 2: Run tests.** Expected: FAIL.
- [ ] **Step 3: Implement `Metrics.kt`.**
- [ ] **Step 4: Run `./gradlew :analysis:test`.** Expected: PASS.
- [ ] **Step 5: Commit** (`kotlin: set and session metrics`).

### Task 13: The batch pipeline and its JSON summary

**Files:**
- Create: `Pipeline.kt`, `Summary.kt`
- Test: `PipelineTest.kt` (port of `tests/test_pipeline.py`), `PhysicsTest.kt` (port of `tests/test_physics.py`), `PipelineOracleTest.kt`
- Modify: `bench/Benchmark.kt` (stages of the pipeline), `BenchmarkTest.kt`

**Interfaces:**
- Consumes: Tasks 3–12.
- Produces:
  - constants of `pipeline.py` (`ALGORITHM_VERSION = "1"`, `KINDS`, `SNATCH_HANDS`, `WARN_NOMINAL_RATE`, `WARN_CARRIED_CALIBRATION`, `PRE_CALIBRATION_WARN_S`, `LABEL_MATCH_S`, `GAP_TILT_*`)
  - `data class AnalysisConfig(val calibration: CalibrationConfig = CalibrationConfig(), val anchors: AnchorConfig = AnchorConfig(), val classifier: ClassifierConfig = ClassifierConfig(), val powerFloorW: Double? = null)`
  - `data class RepLabel(val kind: String? = null, val hand: String? = null)`; labels are `Map<Long, RepLabel>` keyed by the low's sensor sample index (`session_io.LABELS_KEYED_BY`)
  - `class Motion(val q: Mat, val bias: Mat, val kin: Kinematics, val rawAnchors: List<Anchor>, val stretches: List<Stretch>, val anchors: List<Anchor>, val v: Mat, val pos: Mat, val P: DoubleArray, val suspect: BooleanArray, val suspectOpen: Boolean = false)`
  - `fun calibrateRun(imu: ImuData, bell: BellProfile, ccfg: CalibrationConfig, prior: Calibration?): Triple<Calibration, ImuData, MutableList<String>>`, `fun motionStages(imu: ImuData, calib: Calibration, bell: BellProfile, cfg: AnalysisConfig, forward0: DoubleArray? = null, motion0: StretchMotion? = null, suspect0: Boolean = false): Motion`, `fun mapMarkers(run: Run, markers: List<Pair<Double, String>>): List<Pair<Long, String>>`, `fun analyseRun(run: Run, bell: BellProfile = BellProfile(), cfg: AnalysisConfig = AnalysisConfig(), labels: Map<Long, RepLabel>? = null, priorCalib: Calibration? = null): SessionResult`
  - `class SessionResult(val calib: Calibration, val sets: List<SetResult>, val metrics: SessionMetrics, val durationS: Double, val warnings: List<String>, val algorithmVersion: String, val setMetrics: List<SetMetrics>, val t: DoubleArray)` with `fun summary(): JsonObject` producing **the same keys and structure as Python's `SessionResult.summary()`** (`Summary.kt` holds the JSON conversion, including Python's `_jsonable` rules: NaN/inf → null, sets → sorted lists, dataclasses → objects with the Python field names in snake_case).

- [ ] **Step 1: Port `tests/test_pipeline.py` and `tests/test_physics.py`.** Add `tinyRunsDoNotCrash` (Review Focus 2): `analyseRun` on runs of 0, 1 and 10 samples throws `CalibrationError` (or `IllegalArgumentException` for 0 samples, as Python), never `IndexOutOfBoundsException` / `ArithmeticException`.
- [ ] **Step 2: Write `PipelineOracleTest`**: for every scenario, (a) `motionStages` after `calibrateRun` equals `motion/*.npy` and `motion/anchors.json`; (b) `analyseRun(run).summary()` equals `result.json` (deep JSON comparison with the global tolerances, `algorithm_version` skipped) and each rep's `path` equals `paths.json`; `no_still` throws `CalibrationError` with `result.json`'s message.
- [ ] **Step 3: Run tests.** Expected: FAIL.
- [ ] **Step 4: Implement `Pipeline.kt` and `Summary.kt`** (including `_tilt_correction` after unbridged gaps and the backward integration before the calibration window).
- [ ] **Step 5: Run `./gradlew :analysis:test`.** Expected: PASS.
- [ ] **Step 6: Switch `Benchmark.batch`** to time `scaleRun`, `calibrateRun`, `motionStages`, `buildSets` + paths + metrics (the rest of `analyseRun`) and `total`; update `BenchmarkTest`'s stage names. Run tests; the 30-minute tile must finish without `OutOfMemoryError` under `-Xmx512m` (set `maxHeapSize = "512m"` on the slow test task) (Review Focus 5).
- [ ] **Step 7: Commit** (`kotlin: batch pipeline and session summary`).

### Task 14: The live analyser

**Files:**
- Create: `Live.kt`
- Test: `LiveTest.kt` (port of `tests/test_live.py`), `LiveOracleTest.kt`
- Modify: `bench/Benchmark.kt` (live timing), `BenchActivity.kt` (button "Run live (30 min)"), `BenchmarkTest.kt`

**Interfaces:**
- Consumes: Task 13.
- Produces:
  - `PROCESS_EVERY_S = 0.25`, `CONTEXT_S = 2.0`, `MAX_WINDOW_S = 6.0`, `DESCENT_MIN_MS = 0.5`, `LOCKOUT_CONFIRM_S = 0.15`
  - `sealed interface LiveEvent { fun toJson(): JsonObject }` with `data class CalibrationEvent(val ok: Boolean, val warnings: List<String>)`, `data class SetStart(val set: Int, val t: Double)`, `data class RepEvent(val set: Int, val rep: Int, val kind: String, val hand: String, val powerW: Double, val peakPowerW: Double, val peakVelocityMs: Double, val apexM: Double, val flags: List<String>, val path: List<DoubleArray>)`, `data class SetEnd(val set: Int, val t: Double, val metrics: SetMetrics)`, `data class Warning(val message: String)`; `toJson()` gives exactly Python's event dicts (`"type": "calibration" | "set_start" | "rep" | "set_end" | "warning"`, same keys, path rounded to 3 decimals).
  - `class LiveAnalyser(bell: BellProfile, cfg: AnalysisConfig, rateHz: Double, accRangeG: Int, gyroRangeDps: Int, rateEstimated: Boolean = false, priorCalib: Calibration? = null) { fun feed(firstIndex: Long, raw: ShortArray /* n×6 */): List<LiveEvent>; fun finish(): SessionResult }`
  - `Benchmark.live(run: Run, bell: BellProfile = BellProfile()): LiveTiming` with `data class LiveTiming(val feeds: Int, val p50Ms: Double, val p99Ms: Double, val maxMs: Double, val totalMs: Double)`, feeding 19-sample packets.

- [ ] **Step 1: Port `tests/test_live.py`** (its `LONG`, `SHORT`, latency and runtime assertions included; `MAX_RUNTIME_S` applies on the JVM). Add `overlappingPacketsAreNotDoubled` (Review Focus 3): feeding a run where every 10th packet is sent twice and one packet overlaps the previous one by 7 samples gives the same events and the same `finish().summary()` as feeding it cleanly.
- [ ] **Step 2: Write `LiveOracleTest`**: for every scenario, feeding the run in 19-sample packets gives exactly the events of `live_events.json` (same order, same `last_index_fed`, JSON-equal within tolerance), and `finish().summary()` equals `live_finish.json`.
- [ ] **Step 3: Run tests.** Expected: FAIL.
- [ ] **Step 4: Implement `Live.kt`.**
- [ ] **Step 5: Run `./gradlew :analysis:test`.** Expected: PASS.
- [ ] **Step 6: Add `Benchmark.live`, the bench button, and the test** (`live` on the `swings` run returns `feeds` = number of 19-sample packets and ordered percentiles). Build `./gradlew :bench:assembleDebug`. Expected: builds.
- [ ] **Step 7: Commit** (`kotlin: live analyser; live timing in the speed-check app`), and tell the lifter that a new speed-check APK with batch and live timings is in CI.

### Task 15: The final rep put down from the top counts

The decisions file's open item: "Final rep put down from the top (no closing backswing): live counts it, batch does not ... Decide one policy (likely: count it — the concentric phase is complete)". Spec §7.5: "Recommended: count it".

**Files:**
- Modify: `powerkettle/sim_motion.py` (`Snatch(put_down: bool = False)`: the last rep goes from its lockout straight down to the floor, no backswing), `tests/oracle/scenarios.py` (scenario `put_down`: `[Rest(3), Snatch(6, "R", put_down=True), Rest(5)]`), a Python test in `tests/test_simulate.py` for the new option (`truth.reps` has 6 snatches, the last one's `i_end` at the floor rest)
- Modify: `Reps.kt` (`segmentReps` / `buildSets`), `Pipeline.kt` (`ALGORITHM_VERSION = "2"`)
- Test: `PutDownTest.kt`

**Interfaces:**
- Produces: in batch, a top followed by a floor rest with no low in between closes a rep whose `iEnd` is the rest's first sample; flagged `"put_down"` (no eccentric work or cycle time measured: `workEccJ` and `cycleS` NaN, as a live rep).

- [ ] **Step 1: Add the simulator option and its Python test.** Run `pytest tests/test_simulate.py -q`. Expected: PASS (all old tests too).
- [ ] **Step 2: Write `PutDownTest`**: on `put_down`, `analyseRun` finds 6 snatches (truth count from `truth.json`), the last flagged `put_down`, kinds and hands equal to the truth; the live analyser's rep count equals the batch count; every other scenario's oracle comparison in `PipelineOracleTest` still passes unchanged.
- [ ] **Step 3: Run tests.** Expected: FAIL (batch finds 5).
- [ ] **Step 4: Implement the policy** in `Reps.kt`; set `ALGORITHM_VERSION = "2"`.
- [ ] **Step 5: Run `./gradlew :analysis:test`.** Expected: PASS. If an existing scenario's result changes (a set whose last rep was put down), compare it with `truth.json`, explain the difference in the commit message, and switch that scenario's result check from the oracle to the truth (rep count, kinds, hands; power within 10 % of truth as `tests/test_pipeline.py` does).
- [ ] **Step 6: Commit** (`kotlin: a rep put down from the top counts (algorithm 2)`).

### Task 16: A gap in the middle of a pull no longer loses reps

The decisions file's must-fix: "Unbridged 0.3–0.5 s gap mid snatch pull → ~90° heading jump; per-stretch motion forward follows the post-gap heading and pre-gap reps in that set are lost without a flag. Fix: split stretches at unbridged-gap restarts (`orientation.gap_regions`) for a per-piece motion axis/sign (batch and live)".

**Files:**
- Modify: `Anchors.kt` (`stretchForwards` / `detectAnchorsAndForwards` split a stretch at each unbridged-gap restart from `gapRegions`, each piece with its own motion sums, axis and sign), `Live.kt` (the same split for the window's stretches)
- Test: `GapPullTest.kt`

- [ ] **Step 1: Write `GapPullTest`**: on `gap_pull`, batch and live both find every truth rep of the L set except the one containing the gap, which is reported and flagged `gap`; reps before the gap keep their truth kind and hand; the R set is unaffected; `gap_bridged` and every other scenario's results are unchanged (oracle comparison still passes).
- [ ] **Step 2: Run tests.** Expected: FAIL (pre-gap reps lost).
- [ ] **Step 3: Implement the split.**
- [ ] **Step 4: Run `./gradlew :analysis:test`.** Expected: PASS. `gap_pull`'s result check switches from the Python oracle (which has the bug) to the truth, as in Task 15 Step 5.
- [ ] **Step 5: Commit** (`kotlin: split stretches at unbridged gaps; reps before a mid-pull gap are kept`).

### Task 17: One result for a session of several runs

Spec §5.1/§7.5: a box restart starts a new run; "one session result across runs (set numbering, best efforts, density), later runs carrying over the previous run's mounting and calibration as `analyse_run` already does".

**Files:**
- Create: `Session.kt`
- Test: `SessionTest.kt`

**Interfaces:**
- Consumes: Tasks 3, 13.
- Produces: `class SessionAnalysis(val runs: List<RunAnalysis>, val sets: List<SessionSet>, val metrics: SessionMetrics, val durationS: Double, val warnings: List<String>, val algorithmVersion: String) { fun summary(): JsonObject }`; `class RunAnalysis(val index: Int, val result: SessionResult?, val error: String?)` (`error` = the `CalibrationError` message of a run that could not be analysed); `class SessionSet(val number: Int /* 1-based across the session */, val run: Int, val set: SetResult, val metrics: SetMetrics)`; `fun analyseSession(recording: Recording, bell: BellProfile = BellProfile(), cfg: AnalysisConfig = AnalysisConfig(), labels: Map<Long, RepLabel> = emptyMap()): SessionAnalysis`. Runs are analysed in order, each with the previous analysed run's calibration as `priorCalib` (as the Python CLI's `analyse` does); empty runs are skipped; `durationS` is the sum of the runs' durations; `metrics` = `sessionMetrics(all sets, durationS, cfg.powerFloorW)`. Labels apply per run by sample index (a run's indices restart at 0 after a box restart, so a label is matched only within the run whose time span holds its `phone_ms`: `RepLabel` gains `val phoneMs: Double? = null`, used to pick the run when given). `summary()` = `{"algorithm_version", "duration_s", "warnings", "metrics", "sets": [{"number", "run", ...the set fields of SessionResult.summary...}], "runs": [{"index", "error", "calibration", "duration_s", "warnings"}], "reps": [...each with "set" = session set number and "run"]}`.

- [ ] **Step 1: Write `SessionTest`**: build a two-run `Recording` from `snatch_lr` split at the rest between the L and R sets (run B's indices restart at 0, B starts mid-rest so it has a still window) → 2 sets numbered 1 and 2, session rep count and work equal the sum of the runs', best efforts equal those of all reps together; the same with run B starting mid-set (no still window) → run B is analysed with the carried calibration and `WARN_CARRIED_CALIBRATION` in its warnings; a run that cannot calibrate and has no prior (first run without a still window) → `RunAnalysis.error` set, the later runs still analysed; a single-run recording gives the same metrics and reps as `analyseRun`.
- [ ] **Step 2: Run tests.** Expected: FAIL.
- [ ] **Step 3: Implement `Session.kt`.**
- [ ] **Step 4: Run `./gradlew :analysis:test`.** Expected: PASS.
- [ ] **Step 5: Commit** (`kotlin: one session result across runs`).

### Task 18: Desktop command line and documentation

**Files:**
- Create: `android/cli/build.gradle.kts`, `android/cli/src/main/kotlin/org/powerkettle/cli/Main.kt`, `android/cli/src/test/kotlin/org/powerkettle/cli/MainTest.kt`
- Modify: `android/settings.gradle.kts` (include `:cli`), `.github/workflows/ci.yml` (`kotlin` job runs `:cli:test` too), `README.md`, `docs/superpowers/decisions/2026-10-14-m1-m2-rulings.md` (entry for the port's decisions: algorithm 2's two policy changes, Python frozen)

**Interfaces:**
- Consumes: Tasks 3, 13, 17.
- Produces: `fun main(args: Array<String>)` with `fun run(args: List<String>, out: PrintStream, err: PrintStream): Int`; commands `info FILE.pkraw` (text identical to `python -m powerkettle info`), `analyse FILE.pkraw [--bell bell.json] [--json OUT.json]` (the report layout of Python's `_report`, per set and per rep, for the session from `analyseSession`; sets numbered across runs; `--json` writes `SessionAnalysis.summary()`; `--bell` reads a JSON object with the Python field names). Exit codes as Python's (0 ok, 1 error or nothing analysed). The `application` plugin with `mainClass = "org.powerkettle.cli.MainKt"` and `applicationName = "powerkettle"`; `./gradlew :cli:installDist` gives `android/cli/build/install/powerkettle/bin/powerkettle`.

- [ ] **Step 1: Write `MainTest`**: for every scenario, `run(["info", run.pkraw])` prints exactly `info.txt`; `analyse` on `mixed_demo` prints one `set N:` line per set and one rep row per rep of `SessionAnalysis`, with rep counts equal to the summary's; `--json` writes a file equal to `analyseSession(...).summary()`; a missing file gives exit code 1 and `error: ...` on stderr.
- [ ] **Step 2: Run `./gradlew :cli:test`.** Expected: FAIL.
- [ ] **Step 3: Implement `Main.kt`** (no argument-parsing library: a small hand parser).
- [ ] **Step 4: Run `./gradlew :cli:test :analysis:test`.** Expected: PASS.
- [ ] **Step 5: Update `README.md`**: the Kotlin analysis in `android/analysis` is the current one; the Python package, its CLI and the Colab notebook are a frozen reference that still reads `.pkraw` files ("not kept in step with the Kotlin analysis"); how to run the Kotlin CLI (`cd android && ./gradlew :cli:installDist`, then `cli/build/install/powerkettle/bin/powerkettle info FILE.pkraw`); the speed-check APK and its README; development commands (`cd android && ./gradlew test`). Add the decisions entry.
- [ ] **Step 6: Commit** (`kotlin: desktop command line; README says which analysis is current`).

---

## Not in this plan

- Part 2 (box buffer, `resume`, simulated box) and part 3 (the Android app) get their own plans. In particular, reading a recording whose packets overlap after a `resume` rewind (the box resends up to ~10 s, more than `RING_TOLERANCE_SAMPLES`) is designed with the protocol change in part 2.
- The `.npz` session format of `session_io.py` is not ported: the app stores the raw `.pkraw` plus the JSON result (spec §6.3).
- The simulator is not ported: Python stays the fixture generator.
