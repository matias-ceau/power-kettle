# PowerKettle speed check (`:bench`)

A one-screen app that checks, on the phone, how fast the analysis runs and how much memory it
needs. It does not need the box: it analyses a 30-minute session made by repeating a short
simulated recording.

The targets (spec §7.3):

- **live**: each live update well under **100 ms**;
- **batch**: the whole 30-minute session analysed in under about **10 s**.

## Install

1. On GitHub, open the latest CI run of the branch (Actions, workflow "CI") and download the
   artifact `powerkettle-bench-apk` from the `bench-apk` job. Unzip it: it holds two apps,
   - `large/debug/bench-large-debug.apk`, "PowerKettle bench": asks Android for extra memory, so
     it always finishes; use it for the **times**;
   - `normal/debug/bench-normal-debug.apk`, "PowerKettle bench (normal memory)": runs with the
     memory a normal app gets; use it for the **memory** answer: if a run finishes there, the
     analysis fits a normal app; if it says OUT OF MEMORY, it does not.
2. Copy the `.apk` files to the Pixel and open each. Allow installing from this source when
   Android asks. (They are debug-signed; Play Protect may ask for a scan, choose "Install
   anyway".) Both can be installed at the same time.

## Run

Open "PowerKettle bench". There are three run buttons; each takes from a few seconds to about a
minute, and the buttons stay grey until it is done.

- **Run batch (30 min)**: analyses the whole 30-minute session at once, as the app will when a
  session is saved. The screen shows the time of each step in milliseconds and the `total`.
  Target: `total` under about 10 000 ms. The steps' times are not comparable with runs of the
  app built before 2026-12-17 (the memory changes): `motionStages` now ends after the scaled
  data is released, and velocity, position and power are integrated in the last step.
- **Run batch (30 min, gaps)**: the same session with a few short Bluetooth dropouts (0.4 s each,
  one every 5 minutes). Dropouts make the analysis redo part of its work (the orientation around
  each dropout, a few times), so this batch is a little slower than the one without dropouts;
  on the desktop JVM both fit the same smallest heap. Same target.
- **Run live (30 min)**: feeds the session to the live analysis in small pieces, as the box sends
  them, then finishes it. `p50`, `p99` and `max` are the time of one live update (half of them
  are faster than `p50`, 99 in 100 faster than `p99`); `finish` is the end-of-session analysis
  of everything fed (the live analysis keeps only the raw samples for it). Target: `p99` and
  `max` well under 100 ms.

Under the times, every result also shows two memory lines:

- `memory class ... MB, large memory class ... MB, this app (...) ... MB`: the memory Android
  gives a normal app on this phone, the memory it gives an app that asks for more, and what this
  test app got (`largeHeap` for "PowerKettle bench", `normal heap` for the "normal memory" one);
- `peak heap used ... MB`: the most memory in use at any moment of the run. It counts memory not
  yet tidied up, and with extra memory Android tidies up late, so in "PowerKettle bench" this
  number can be far above what the run needs (it is not a measure of need).

Whether the real app needs to ask for more memory is answered by the "normal memory" app: a run
that finishes there fits.

## What to send back

In "PowerKettle bench", run each of the three buttons twice (the first run of each includes a
warm-up and is slower). After each run, tap **Copy results** and paste the text into the
conversation: the phone model, the times and the memory lines. Then run the three buttons once in
"PowerKettle bench (normal memory)" and send those results too.

If the screen says **OUT OF MEMORY** or **FAILED**, copy and send that text as it is: it says
which step stopped and is just as useful.

## Build it yourself

`cd android && ./gradlew :bench:assembleDebug` (both apps; needs JDK 17, an Android SDK with `ANDROID_HOME`
set, and Python 3 with numpy and pytest for the simulated recording).
