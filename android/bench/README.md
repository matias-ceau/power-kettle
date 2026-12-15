# PowerKettle speed check (`:bench`)

A one-screen app that times the analysis stages on the phone, on a 30-minute session (a short
simulated clip repeated). Targets: batch of 30 minutes under about 10 s.

## Install and run

1. On GitHub, open the latest CI run of the branch (Actions, workflow "CI") and download the
   artifact `powerkettle-bench-apk` from the `bench-apk` job. Unzip it: it holds `bench-debug.apk`.
2. Copy the `.apk` to the Pixel and open it. Allow installing from this source when Android asks.
   (The APK is debug-signed; Play Protect may ask for a scan, choose "Install anyway".)
3. Open "PowerKettle bench" and tap "Run batch (30 min)". It takes a few seconds; the screen shows
   the device, the Android version and the time of each stage in milliseconds.
4. Tap "Copy results" and paste them into the conversation. If the screen says OUT OF MEMORY or
   FAILED, copy that instead.

Run it two or three times (the first run includes JIT warm-up) and send the first and the last.

To build it yourself: `cd android && ./gradlew :bench:assembleDebug` (needs an Android SDK,
`ANDROID_HOME` set, and Python with numpy and pytest for the oracle clip).
