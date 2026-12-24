# Android App, Lot 1: Reliable Recording — Implementation Plan

**Goal:** a native app that records a whole session from the box: screen on or off, app in the background, through Bluetooth drops and a killed process, with every missing sample said out loud in the file and on the screen.

**Architecture:** the reference client of the box protocol, until now test code (`TestPhone`), becomes production code in `:box` (`BoxClient`); `TestPhone` stays as a thin adapter around it, so the existing `SimBoxTest` proves the client the app ships. The new `:app` module has three layers: storage (`SessionFile`, `SessionStore`: plain `java.io`), logic (`RecorderEngine`: one thread, no Android, time only through a clock and `tick()`), and Android glue (`RecorderService`, `BleTransport`, the Compose screen). The engine talks to a `BoxTransport`; Bluetooth is one, and in debug builds the simulated box (`SimTransport` around `SimBox`) is another.

**Tech Stack:** Kotlin 2.0.21, JDK 17, AGP 8.13, compileSdk/targetSdk 36, minSdk 31, Jetpack Compose (Material 3), JUnit 5 for JVM tests, AndroidX Test for the emulator smoke test. Package `org.powerkettle.app`.

**Spec:** `docs/superpowers/specs/2026-12-13-android-app-design.md` (§6.2, §6.3 raw files, §8 item 3). Client rules: `docs/hardware/ble-protocol.md`.

## Scope

In: connect, record, stop, reconnect and `resume`, durable raw file, recovery, explicit gaps, session list, share, simulated box, CI build.
Out (lot 2 and later, after the box exists): calibration prompt, live analysis, voice, summary, history charts, labels, settings, import, release signing. The firmware is not touched.

## Global Constraints

- **The box is not built.** Everything here is proven on the JVM against the simulated box, and on an emulator with the simulated box. The Bluetooth code (`BleTransport`) compiles and is reviewed, but has never talked to a box. No document may say otherwise.
- One protocol implementation: `BoxClient`. `SimBoxTest`, `WireTest`, `TraceParityTest` and all `:analysis` / `:cli` / Python tests stay byte-identical and green.
- The `.pkraw` format does not change; the frozen Python reader still reads the files.
- Loss is never silent: what is missing is in the file, in the session's summary and on the screen.
- No signing key in the repository.

## Design decisions (read before any task)

**The client (`BoxClient`).** Same rules and same state machine as `TestPhone`. New, because the app needs them:
- it can be restored with a saved run id and next index (after a killed process);
- `store` may throw: a packet that could not be written is not taken as received, so the next `resume` asks for it again;
- a `start` with no new run id after 5 s is written again (a lost `start` would otherwise record nothing for ever). Added to `ble-protocol.md`.

**The raw file is the only truth.** `sessions/<id>/raw.pkraw` is created complete with its header (temporary file, then rename), then one unbuffered `write` per record: a killed process loses at most the record being written. `fsync` once a second bounds what a power cut can take; the box keeps the last 10 s of sent samples, more than that second. Event records (JSON, key `e` as the web page writes them) carry what sample indices cannot:

| `e` | When | Fields |
|---|---|---|
| `run` | a new run on the box begins | `run_id`, `lost_before` (estimated samples between the previous run's last stored one and this start; 0 for the first run) |
| `disconnect`, `reconnect` | the link went / is back | |
| `storage_error`, `recovered` | writing works again / the file was reopened after a kill | `recovered`: `torn_bytes` |
| `stop` | the session's end | `lost_at_end` (estimated samples taken before the stop and never received), `recovered` true if closed after a kill |

A gap inside a run is the jump in `first_index`, as the format defines; no second record of it is written.
`session.json` is a summary written at the end (temporary file, rename). It is a cache: missing or unreadable, it is rebuilt from the raw file. **A session is unfinished when its raw file has no `stop` event.**

**Recovery.** The file is scanned record by record. The first record that is cut short or cannot be valid (unknown type, wrong length, zeros after a power cut) ends it; the file is truncated there. A cut tail longer than one packet record is first copied to `torn-<offset>.bin`, so no byte is destroyed that could not be a half-written packet. The last `run` event and the packets after it give the run id and the next index for `resume`.

**The engine.** One thread, no blocking. Session state and link state are separate: a session goes on with no link.
- Reconnects for as long as a session runs: waits of 1, 2, 4, then 5 s; an attempt that says nothing for 50 s is dropped.
- A link on which nothing arrives for 5 s (the box reports every second) is dead whatever Android says: closed and reconnected.
- **Storage failure (full disk):** the half-written record is cut off, the link is closed, and nothing is taken as received. The box then buffers, as in any drop. The engine tries the file every 2 s and, when it can write, reconnects and resumes: with less than about 9 minutes of trouble nothing is lost. The screen and the notification say that nothing is being saved. Starting needs 50 MB free (an hour is 17 MB).
- **Stop** with a live link first waits (at most 1.5 s) for the samples taken before the tap, then writes `stop`. With a backlog or without a link it ends at once and `lost_at_end` says how much was left on the box. The screen asks before doing that.
- A packet that cannot be decoded is dropped and counted; the jump it leaves is repaired like any other.

**Android.**
- Foreground service, type `connectedDevice`, `START_STICKY`, partial wake lock during a session. When Android restarts it after a kill it continues the unfinished session by itself; if Android refuses the foreground start, a notification asks the lifter to open the app, which offers Continue / Finish.
- Bluetooth: scan for the service UUID, connect, MTU 247, high priority, subscribe to the three characteristics, read status and buffer, then hand over. One GATT operation at a time. An MTU too small for the 28-byte status is a failed connection.
- Share: a zip of the session's directory, built in the cache, through `FileProvider`.
- The simulated box is in `src/debug` only; release builds do not contain a way to select it. Its sessions carry `"simulated": true` and are labelled on screen.

## Review Focus

1. Killed while writing, at any byte: the file reopens, one run, no gap, samples equal the source.
2. Full disk in the middle of a record: nothing half-written stays, nothing is taken as received, it goes on when there is room.
3. A drop longer than the box's buffer, a restarted box, a stop without a link: each leaves its count in the file, the summary and the state shown.
4. A link that is dead while Android says connected.
5. The Bluetooth thread, the UI thread and the recorder thread share nothing but posted messages and one state flow.

### Task 1: `BoxClient` in `:box`
- [x] Tests (`BoxClientTest`): restored run resumes with no gap; a store that throws does not advance the index and the packet comes again; a lost `start` is written again after 5 s; a bad packet throws and changes nothing.
- [x] Implement; `TestPhone` delegates to it with its public surface unchanged; `SimBoxTest` untouched and green. Protocol document: the `start` rule.

### Task 2: `:app` module and storage
- [x] Tests (`SessionStoreTest`): bytes equal `writeRawLog`; a cut at every byte of the last records recovers the records before it; zeros and garbage tails; a failed partial write leaves only whole records; summary, rebuild, unfinished detection, zip.
- [x] Implement `SessionFile`, `SessionScan`, `SessionStore`.

### Task 3: `RecorderEngine`
- [x] Tests (`RecorderEngineTest`, against `SimTransport` in virtual time): a clean minute; a 1-minute drop; kill mid-record then resume; late resume (12 minutes); restarted box; full disk then room; full disk to the end; silent link; stop live, during catch-up, without a link; lost notifications; failed connection attempts; refused start.
- [x] Implement the engine and `SimTransport`.

### Task 4: Android glue and screen
- [x] `BleTransport`, `RecorderService`, `MainActivity` (Compose), share, debug controls (drop, restart). Lint clean.

### Task 5: Emulator
- [x] Instrumented smoke test: connect to the simulated box, record through a drop with the app in the background and the screen off, stop, read the file back. By hand: kill the process while recording, look at what comes back.

### Task 6: CI and documents
- [x] CI job `app`: JVM tests, lint, debug APK artifact, instrumented test compiled. README: install, run with the simulated box, what is untested. Build guide: names of the app's screen elements in section 8a. Rulings.
