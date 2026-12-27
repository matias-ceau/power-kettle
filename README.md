# Power Kettle

A small sensor that sticks to a 32 kg kettlebell and measures **power**, the
way a cycling power meter does for a bike, plus velocity, work, rep counts and
rep paths. A BMI160 motion sensor and an ESP32-C3 stream raw data over
Bluetooth to a phone. The analysis that is being developed is the **Kotlin**
one in `android/analysis` (algorithm version 5), which will run in the Android
app; a desktop command line and a speed-check app for the phone are built on it.
The earlier Python package `powerkettle`, its command line and the Colab
notebook are kept as a frozen reference (see below). This repository has the
build guide, firmware, web flasher and a "record raw data" page.

## Links

- Design spec: [docs/superpowers/specs/2026-10-14-power-kettle-design.md](docs/superpowers/specs/2026-10-14-power-kettle-design.md)
- Plans: [milestone 1, data pipe](docs/superpowers/plans/2026-10-14-m1-data-pipe.md),
  [milestone 2, analysis core](docs/superpowers/plans/2026-10-14-m2-analysis-core.md)
- Hardware build guide: [docs/hardware/build-guide.md](docs/hardware/build-guide.md)
  (with the [wiring diagram](docs/hardware/wiring.svg))
- Bluetooth protocol and the box's buffer (what the firmware keeps through a
  drop, and the `resume` command): [docs/hardware/ble-protocol.md](docs/hardware/ble-protocol.md)
- Android app: [design](docs/superpowers/specs/2026-12-13-android-app-design.md),
  [plan of the first part](docs/superpowers/plans/2026-12-24-android-app-recording.md)
- Validation recording protocol: [docs/hardware/recording-protocol.md](docs/hardware/recording-protocol.md)
- App (served by GitHub Pages): <https://matias-ceau.github.io/power-kettle/>
  - Flash the firmware (desktop Chrome): `.../flash.html`
  - Record a session (Chrome on Android): `.../record.html`. After one visit
    with internet it also opens without.

  The site is deployed from the `main` branch by GitHub Actions. In the
  repository settings, Pages, Source must be set to **GitHub Actions** (see the
  build guide).

## Switch, charging and flashing

The slide switch has two positions: **ON** and **OFF / CHARGE**. To charge,
switch OFF and plug a USB cable into the C3; the same cable flashes the
firmware. With the switch ON a cable also charges, though possibly not quite to full.
Never plug a charger into the TP4056 board's own socket. See the build guide
for why.

## Which analysis is current

The Kotlin analysis in `android/analysis` (package `org.powerkettle.analysis`)
is the current one. It started as a port of the Python package, which is its
test oracle: a script runs the Python analysis on simulated sessions and the
Kotlin tests must reproduce the results (algorithm 1), then deliberately
differ where algorithms 2 to 5 improve on it. The decisions are in
[the rulings](docs/superpowers/decisions/2026-10-14-m1-m2-rulings.md).

The Python package `powerkettle/`, its command line and the Colab notebook are
a **frozen reference**: they still read `.pkraw` files, but they are **not kept
in step with the Kotlin analysis** and their results can differ from it.

## Checking a recording

Recordings are `.pkraw` files, from the Android app (in the shared zip) or the record page. Build the Kotlin
command line (needs **JDK 17**; there is no toolchain auto-download, so a
missing JDK 17 is an error) and summarise or analyse a file:

```bash
cd android && ./gradlew :cli:installDist
cli/build/install/powerkettle/bin/powerkettle info FILE.pkraw
cli/build/install/powerkettle/bin/powerkettle analyse FILE.pkraw [--bell bell.json] [--json OUT.json]
```

`info` shows the duration, number of runs, samples, estimated sample rate,
gaps and dropped samples, the sensor noise in the quietest second (a bench
check), the markers you tapped during recording and a timeline of events, gaps
and markers. `analyse` prints one line per set (numbered across the runs of a
session, with the nearest marker) and a table of reps with power, velocity,
height and flags; `--bell` reads a JSON bell profile (`mass_kg`, ...) and
`--json` writes the full session summary. A file whose last record was cut
short (the app stopped while writing it) is read up to that record, with a
warning line. Exit code 0 is success, 1 an error or nothing analysed.

The frozen Python equivalent (`pip install git+https://github.com/matias-ceau/power-kettle`,
then `python -m powerkettle info FILE.pkraw`) prints the same `info` text.

## Speed check on the phone

`android/bench` is a one-screen Android app that times the Kotlin analysis on
a 30-minute session on the phone. Install and run instructions are in
[android/bench/README.md](android/bench/README.md); CI builds the APK
(`powerkettle-bench-apk` artifact).

## The Android app

`android/app` records whole sessions: screen on or off, app in the background,
through Bluetooth drops. This is its first part: it records and says what is
missing. It does not analyse, speak or show a history yet (check a recording
with the command line above).

**The box is not built yet, so the app has never talked to one.** It is tested
against a simulated box only (on the JVM, and on an Android 16 emulator). The
Bluetooth part compiles and nothing more is known about it. The first checks
with the real box are checks 3 to 7 of section 8a in the
[build guide](docs/hardware/build-guide.md).

**Install** (Android 12 or later):

1. On GitHub: Actions, workflow "CI", latest run of `main`, artifact
   `powerkettle-app-debug-apk`. Download and unzip it on the phone.
2. Open `app-debug.apk` and allow installing from this source when asked.

Each CI build is signed with a throw-away key, so a newer one does not install
over an older one: uninstall first, and **share the sessions you want to keep
before that, uninstalling deletes them**. (A release key is a later step.)

**Try it without the box:** tap **Simulated box**, then **Start**. The app
records a simulated workout in real time. **Drop link** and **Restart box**
make things go wrong: watch the link line and the gap counts, press Home, lock
the screen. **Stop**, then **Share** the session: a zip with `raw.pkraw`,
which `powerkettle analyse` reads. These sessions are marked "simulated".

**With the box** (once built): switch it on, tap **Connect**, allow "Nearby
devices", then **Start**. If the app was closed while recording, Android
normally starts it again and it goes on by itself; otherwise the session is in
the list with **Continue** and **Finish**.

Build and test:

```bash
cd android && ./gradlew :app:testDebugUnitTest          # recorder, storage, recovery (JVM)
cd android && ./gradlew :app:assembleDebug              # app/build/outputs/apk/debug/
cd android && ./gradlew :app:connectedDebugAndroidTest  # needs an emulator or a phone; uninstalls the app
```

## Repository layout

| Path | Contents |
|---|---|
| `firmware/` | PlatformIO project (C++) for the ESP32-C3. Build and flash: `cd firmware && pio run -e c3 -t upload` |
| `android/analysis/` | The current analysis: pure Kotlin/JVM library, tested against the Python oracle |
| `android/cli/` | Desktop command line (`info`, `analyse`) on the Kotlin analysis |
| `android/box/` | The app's side of the Bluetooth protocol (`BoxClient`) and the simulated box |
| `android/app/` | The Android app |
| `android/bench/` | Speed-check app for the phone ([README](android/bench/README.md)) |
| `powerkettle/` | Python package (stdlib + numpy only), frozen reference and oracle generator |
| `tests/` | pytest tests for the Python package and the oracle generator (`tests/oracle/`); `tests/browser/`: checks of the pages in Chromium |
| `app/` | Static web app: record page and web flasher (no build step) |
| `docs/` | Spec, plans, hardware build guide and wiring diagram |
| `.github/workflows/` | CI and GitHub Pages deploy |

## Development

```bash
pip install -e '.[dev]' && pytest          # Python tests
cd android && ./gradlew :analysis:test :cli:test :box:test   # Kotlin tests (see below)
cd android && ./gradlew :analysis:slowTest # 30-minute timings in a 256 MB heap (about a minute)
cd android && ./gradlew :analysis:heapCheck # 30-minute memory guard (batch, gaps, live; ~20 s)
cd android && ./gradlew :analysis:speedCheck # 30-minute timings, warm medians per stage (~1 min)
cd android && ./gradlew :analysis:identityDump -PdumpOut=/tmp/a.txt # every result, for byte-equal checks (~1 min)
cd app && npm test                         # JavaScript tests
cd firmware && pio test -e native          # firmware logic tests (no hardware)
node tests/browser/offline.cjs             # the pages in Chromium (see tests/browser/README.md)
```

The Kotlin tests need **JDK 17** and, for the oracle they compare against,
**Python 3 with numpy and pytest** (`pip install numpy pytest`; the oracle
generator imports a pytest module). Name the two modules as above: a plain
`./gradlew test` also configures the `:bench` and `:app` apps, which need an **Android
SDK** (`ANDROID_HOME`); with one, `./gradlew :bench:assembleDebug` builds the
speed-check APK.
