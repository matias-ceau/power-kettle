# Power Kettle: native Android app and box-side buffer — design

Date: 2026-12-13
Status: Draft, awaiting the lifter's approval (builder check done)
Replaces: spec 2026-10-14 §8 (companion app as a PWA) and §2's "all analysis is one Python
package" principle. Everything else in that spec (hardware, sensor setup, the analysis method in
§5–7) still holds.

## 1. Why

The web record page (milestone 1) works, but in use it is fragile and the workflow is poor:

- **Data loss.** When Bluetooth drops, the box stops sampling and throws away its 4 s buffer; on
  reconnect it starts a new run from zero (firmware `main.cpp`, "link lost" branch). Everything
  during the drop is lost and the recording is split in pieces, which the analysis handles worst.
  Chrome makes drops more likely: it slows or discards pages in the background and with the
  screen locked.
- **Screen.** The page only works reliably with the screen on. The lifter does not want the
  screen on for a whole workout (battery), though it will sometimes be on.
- **Workflow.** Seeing any result means moving a file to Drive, then to a computer, then running
  a command line tool or a Colab notebook.

The lifter wants a real Android app: record a whole workout reliably with the screen on or off,
hear results as it goes if wanted, and see everything on the phone afterwards, with no computer.

## 2. Goals, non-goals, anti-goals

### Goals

1. A **native Android app** (Kotlin) that connects to the box, records a whole session with the
   screen on or off, and survives the app being backgrounded, the screen locking, and Bluetooth
   drops.
2. **No data lost on a Bluetooth drop of up to about 8 minutes**: the box keeps sampling during
   the drop, buffers in RAM then in its flash, and sends the backlog when the link is back. The
   session stays one continuous run.
3. **All analysis on the phone, in Kotlin**: live during the session (for voice), and a full
   analysis at the end that is the stored, authoritative result. Re-analysis of every stored
   session when the analysis changes.
4. **Voice feedback**, on/off in settings: after each set, e.g. "Set 3: 10 snatches, 420 watts
   average". Optional beep per rep, off by default.
5. Session summary and history on the phone. Export of a session to Drive through the share
   sheet as a backup.

### Non-goals (this version)

- Workout modes (rep targets, power floor, timed tests, drop-off alerts; old spec §8.5). They
  come after this version works on real workouts. *(My call: they were not part of what the
  lifter asked for; they build on top of the live analysis and lose nothing by waiting.)*
- iPhone. Play Store distribution. Firmware updates over Bluetooth.
- Storing a whole session in the box: an hour of raw data is about 17 MB, the board has 4 MB.
- Changing the hardware.

### Anti-goals (a failure even if it technically works)

- Silent data loss: a drop, a killed app or a full buffer must never lose data without the
  recording saying so (an explicit gap) and the app showing it.
- An app that needs the screen on, or Chrome, to keep recording.
- An app that needs a computer for normal use.
- Losing the raw data: every session's raw samples are kept so it can be re-analysed.

## 3. Constraints

- **Box:** ESP32-C3 SuperMini (400 KB SRAM, 4 MB flash), BMI160 at 400 Hz, accel + gyro
  12 bytes/sample: 4.8 KB/s raw. Single core: while the flash is being erased or written, code
  that runs from flash stalls (tens of ms per 4 KB sector erase). The BMI160 FIFO holds about
  200 ms. Flashing still happens once over USB from a computer (web flasher, desktop Chrome).
- **Phone:** the lifter's **Pixel 10 Pro on an Android 17 developer build**. Stock Google Android
  is the least aggressive about killing background apps, so no maker-specific workarounds are
  needed. A developer build can change Bluetooth or background-service behaviour between updates:
  the app targets the newest stable Android SDK and is checked on the lifter's Android 17 build.
- **Hardware:** **the box is not built yet.** Nothing has run on a box or on this phone. All
  bench and phone checks are done by the lifter, following written steps, once the box exists.
- **Distribution:** an APK installed by hand (sideloaded), built by GitHub Actions.
- **Analysis maturity:** the analysis has been tuned on simulated data only; no real recording
  has been analysed yet and no fix from real data has been made. So porting it now costs no
  lost tuning, and the first real sessions will drive tuning in the Kotlin version.

## 4. Approaches considered

| | Approach | Trade-off |
|---|---|---|
| A | Kotlin app with the existing Python analysis embedded (Python runtime inside the APK) | Same numbers as the CLI and notebook, no port. APK +30–40 MB, slower start, live speed on the phone unmeasured. |
| **B** | **Kotlin app, analysis rewritten in Kotlin** | Small, fast, one language in the app. Costs a port of ~4,200 lines of numeric Python. |
| C | Native shell around the existing web page | Rejected: the web part stops with the screen off, so live analysis and voice stop too. |
| D | Flutter / React Native | Rejected: the analysis question stays the same, nothing gained over Kotlin. |

**Picked: B** (the lifter's choice). The usual cost of B, keeping two analyses in step through
tuning, does not apply: nothing has been tuned on real data yet. From the port on, **the Kotlin
analysis is the one that is developed**; the Python package is kept as a frozen reference (§7.4).

The box-side buffer: RAM only (~30 s) or RAM + flash (~8 min). **Picked: RAM + flash, about
8 minutes** (the lifter's choice), so walking off with the phone or taking a call loses nothing.

## 5. The box: keep sampling through a drop

### 5.1 Behaviour (decided)

- Today: on disconnect, streaming stops and the ring is discarded; `start` begins a new run.
- New: on disconnect **during a stream**, the box keeps sampling with the same sample index.
  Samples go to the RAM ring as now. While disconnected, when the RAM ring fills, the oldest
  samples spill to a **flash ring** in a dedicated data partition. Flash is written only while
  disconnected **or while a backlog is still being sent** after a reconnect (live samples keep
  spilling behind the backlog until it is gone, so catch-up never drops live data and indices stay
  in order). With no backlog, streaming behaves exactly as today and never touches flash.
  *(Correction after review: "only while disconnected" could not work with in-order catch-up,
  because the RAM ring is full at reconnect and empties only after the flash part is sent.)*
- Capacity target: about 8 minutes of samples in total (flash ring about 2.3–2.5 MB, the rest of
  the 4 MB holding the app and the partition table). The exact split is the builder's.
- If the drop outlasts the buffer, the oldest samples are overwritten. The gap is explicit in the
  sample indices (as today with `first_index`), never silent.
- A new control command, **`resume`**, carries the next sample index the phone still needs. The
  box replies by sending, in the existing `imu_stream` packet format, every sample it still holds
  from that index on (flash, then RAM, then live), then carries on live. Same run, same indices,
  no gap if nothing was overwritten. If the asked-for index is older than anything held, it sends
  from the oldest held sample and the gap shows in `first_index`.
- The box **keeps the last few seconds of samples it has already sent** (target about 10 s,
  builder's call) so that `resume` can rewind to them: notifications are fire-and-forget, and the
  phone may die after receiving packets but before writing them. *(My call.)*
- **Box restart mid-session** (battery cut, switch knocked, watchdog): the buffers and the sample
  count are lost. The status carries a **boot/run ID** so the app can tell "my run is still going"
  from "the box restarted". On a restart the app sends `start`, and the **session continues as a
  second run** in the same file, with the gap shown in the summary. *(My call: ending the session
  instead would throw away a workout over a knocked switch.)* The analysis therefore merges runs
  within a session (§7.5).
- `start` keeps its meaning: a new run from index 0, buffers cleared. `stop` ends the stream and
  clears the buffers. The web record page (which sends `start` on reconnect) keeps working as
  today.
- Catch-up runs faster than real time. Target: an 8-minute backlog sent within about 2 minutes
  while live samples keep arriving (needs ATT MTU 247, a short connection interval the phone asks
  for, and more packets per loop than the current 4). Unmeasured; measured on the bench.
- The status characteristic reports how many samples are waiting to be sent (backlog), so the
  app can show catch-up progress. How (status version 2 or a new field) is the builder's.
- The new partition table means the box is reflashed once over USB with the web flasher (the
  manifest is updated to the full image). The build guide's flashing section gets a note.

### 5.2 Left to the builder

- RAM ring size (target about 30 s, bounded by free heap after NimBLE), flash ring layout,
  sector pre-erase strategy (for example erase ahead in the background while disconnected, or
  erase the whole ring at `start` before data is needed), and how to keep sensor reads from
  being starved during erases (the 200 ms FIFO is the budget).
- Wear: an ordinary workout with a few drops writes little; the ring writes round-robin.
- What happens to the backlog when the box is switched off: it is lost (RAM) and the flash ring
  is invalid at boot. Acceptable.
- Native unit tests for the ring and `resume` logic (the existing `pio test -e native` setup),
  plus a bench test: drop the link (walk away / switch phone Bluetooth off) for 1 min and 8 min,
  check the recording has one run and no gap.

## 6. The Android app

### 6.1 How the lifter uses it

```
Home                         Recording                    Summary
┌───────────────────────┐    ┌───────────────────────┐    ┌───────────────────────┐
│ PowerKettle  ● 3.92 V │    │ 23:41        ● linked │    │ 13 Dec · 38 min       │
│                       │    │                       │    │ snatch 120 · swing 40 │
│     [  START  ]       │    │   Set 4 · 7 reps      │    │ avg 405 W · 31 kJ     │
│                       │    │   last rep 431 W      │    │ ───────────────────── │
│ Recent                │    │                       │    │ Set 1 snatch L 10 412W│
│  12 Dec  snatch 100   │    │   Set 3: 10 sn 420 W  │    │ Set 2 snatch R 10 398W│
│  10 Dec  swing 150    │    │                       │    │ ...  (tap to relabel) │
│ History ›  Settings › │    │      [ STOP ]         │    │ [Share]  [History]    │
└───────────────────────┘    └───────────────────────┘    └───────────────────────┘
```

- **Home:** box status (connected / searching, battery), Start, recent sessions, links to
  History and Settings. The app remembers the box after the first pairing and connects on its
  own when the box is on and the app is open; no device chooser after the first time.
- **Start:** stand the bell upright for 2 s (the app says so, by voice if voice is on, and
  confirms calibration), then lift. **No marker tapping needed.** The app detects snatch / swing
  and the hand. (Changed 2026-12-27: the recording screen has marker buttons for the validation
  recordings, whose labels must not come from the analysis they are to check.)
- **During the session**, screen on or locked: a persistent notification shows elapsed time,
  rep count and link state, with a Stop action. The recording screen shows elapsed time, set and
  rep count, last rep power, the last finished set, link state, and catch-up progress after a
  drop ("catching up: 1:20 of 3:05").
- **Voice** (on/off in Settings): after each set, "Set N: R snatches|swings, P watts average".
  Optional beep per rep (off by default). After a drop, voice for the missed sets comes once the
  backlog has been analysed (or is skipped if more than one set was missed; builder's call).
- **Stop:** the full analysis runs, then the summary: sets table (kind, hand, reps, avg/best
  power, drop-off), per-rep power bars coloured by kind, session work and density. Tap a set or
  rep to correct its kind or hand; corrections are stored as labels with the session and used
  by the analysis on re-analysis and for tuning.
- **History:** sessions list; trends per kind (rep power, best efforts, weekly work and reps).
- **Settings:** bell profile (the measurements of old spec §3.4, with validation), voice on/off,
  beep per rep on/off, forget box, export all sessions, re-analyse all.
- **Share:** a session as one zip of its whole directory (§6.3: raw `.pkraw` in the unchanged
  format so the Python tools still read it, result, labels, bell profile), through the Android
  share sheet (Drive as backup). **Import** of such zips (one or many) rebuilds the history on a
  new phone. *(My call: a backup that cannot be restored is not a backup; exporting the whole
  folder makes import cheap.)*

### 6.2 Reliability (decided)

- A **foreground service** owns the Bluetooth connection, the recording and the voice, so the
  screen state, the app being in the background, or the UI being closed do not stop a session.
  Android's foreground service type for connected devices is used; the notification is the
  visible cost.
- Every packet is **appended to the session's file in the phone's app storage as it arrives**
  (flushed at least once a second). If the app or the phone dies, the file holds everything up to
  about the last second, and the box still holds what came after: on restart the app reopens the
  unfinished session, reconnects and sends `resume` from the last sample index in the file. An
  unfinished session found at app start is offered as "continue" (box still streaming) or
  "finish" (analyse what is there).
- On a drop the app reconnects by itself, indefinitely while a session runs, then sends
  `resume`. The connection asks for MTU 247 and a high connection priority.
- The app shows the link state at all times and, after a session, any gap that remained
  (sample count and time), never hiding one.

### 6.3 Storage

- One directory per session in app storage: the raw file (`.pkraw`, appended live), the
  analysis result (JSON), labels/corrections, the bell profile and the analysis version it was
  analysed with.
- A small index (Room / SQLite or a JSON file; builder's call) for the sessions list and
  history, rebuilt from the session directories if lost.
- When the app's analysis version is newer than a session's, the session is re-analysed (in the
  background, on demand from Settings, or when opened; builder's call). Raw data is never changed.
- About 17 MB of raw data per hour of recording (less if the builder compresses finished
  sessions); a few hundred MB a year at 3 sessions a week.

### 6.4 Left to the builder

- Minimum Android version (the app only has to run on the lifter's Pixel; Android 12 or later,
  for the modern Bluetooth permissions, is a sensible floor), UI toolkit (Jetpack Compose is the natural choice),
  architecture, charts.
- Text-to-speech engine choice (Android's built-in TTS), voice wording beyond the set sentence.
- Signing: a release key kept as a GitHub Actions secret, so every APK installs as an update
  over the previous one. GitHub Actions builds the APK and attaches it to a GitHub release.

## 7. The analysis in Kotlin

### 7.1 What is ported

The `powerkettle` package's analysis: protocol decoding, `.pkraw` reading/writing, bell model,
calibration, orientation (including gap bridging), kinematics, anchors, reps, classification,
metrics, paths, the batch pipeline (`analyse_run`) and the live analyser (`LiveAnalyser`). The
method (old spec §5–7 and the decisions file) does not change in the port.

### 7.2 Shape (decided)

- A **pure Kotlin/JVM module** with no Android dependency, used by the app. The same module
  builds a small **desktop command line** (`java -jar`) with `info` and `analyse`, so a computer
  can still check a file with the real analysis. (My call: keeps the computer path the lifter
  already has, at almost no cost, and lets the port be tested on a normal JVM.)
- numpy-style array code becomes plain Kotlin arrays/loops; no heavy numeric dependency unless
  the builder finds one needed.

### 7.3 How the port is checked (decided)

- The Python package is the **oracle during the port**: a script runs it on the simulator's
  recordings (the existing `powerkettle.simulate` scenarios) and on `tests/fixtures/golden.pkraw`,
  and writes the inputs and the expected outputs (calibration, anchors, reps with kind/hand/power,
  set metrics, live events) as test fixtures. The Kotlin tests must reproduce them within stated
  tolerances (exact for counts, kinds and hands; a small relative tolerance for floating-point
  values; the builder sets them per quantity).
- The ported unit tests follow the Python tests module by module.
- **Speed is measured early**: once calibration and orientation are ported, time a 30-minute
  simulated session (batch) and the live analyser's per-update cost on the lifter's phone or a
  comparable one. Targets: live update well under 100 ms, batch of a 30-minute session under
  about 10 s.

### 7.4 Python after the port (my call)

- The Python package, its tests, the command line and the Colab notebook stay in the repository
  as they are, as a **frozen reference**: still run in CI, not kept in step with the Kotlin
  analysis after the port. The README says which is current. Retiring them is a later decision.
- The web record page and flasher stay. The record page remains a fallback recorder.

### 7.5 Open analysis items to settle in the port

From the decisions file's "Must-fix / decide before or during M3" list:

- Gap mid snatch pull (split stretches at unbridged-gap restarts or flag "orientation"):
  much rarer with the box-side buffer, still fixed in the Kotlin version.
- Final rep put down from the top: one policy for live and batch. Recommended: count it (the
  concentric phase is complete).
- Cross-run merge: a Bluetooth drop no longer makes a new run (`resume`), and a gap longer than
  the buffer is an explicit gap within one run. A **box restart still starts a new run** (§5.1),
  so the merge is needed: one session result across runs (set numbering, best efforts, density),
  later runs carrying over the previous run's mounting and calibration as `analyse_run` already
  does, since the bell will rarely be upright at a restart.
- Bell profile validation in the Settings screen.
- Thresholds stay as they are; they are tuned on the first real sessions.

## 8. Order of work

The box is not built, so everything is first built and tested without hardware, and the hardware
checks come as written steps for the lifter once the box exists. Three parts, each with its own
plan:

1. **Analysis port to Kotlin** with the Python oracle fixtures. Needs no hardware. The early speed
   check runs on the Pixel through a small test APK the lifter installs (a "benchmark" screen that
   analyses a bundled simulated session and shows the timings).
2. **Box buffer and `resume`**: firmware code and native tests now, plus a **simulated box** on
   the JVM (the same packet format, `resume` behaviour, drops and restarts, fed by simulated
   sessions) that the app's tests run against. The bench checks (catch-up speed, sensor fed
   during erases, 1 min and 8 min drops) become a written checklist added to the build guide, run
   by the lifter after the box is built and flashed. If they miss their targets, the firmware
   design is revisited then.
3. **Android app** on top of both: connection and foreground service with `resume`, live file
   writing, live analysis and voice, summary, history, settings, share, CI build of the APK.
   Until the box exists, the app has a **demo source** (Settings, hidden or developer option) that
   plays a simulated session through the whole app as if a box were connected, so the lifter can
   try the screens, voice and history on the Pixel. The real Bluetooth path is first exercised
   on the lifter's checklist.

The validation recordings of `docs/hardware/recording-protocol.md` are then made with the app
(changed 2026-12-27: with marker buttons, not by relabelling
sets in the summary), and the first tuning happens in the Kotlin analysis.

## 9. Answers from the lifter (2026-12-15)

- Phone: Pixel 10 Pro, Android 17 developer build (§3).
- Box: not built yet; the lifter runs the hardware checks from written steps once it is (§3, §8).
