# App and Firmware Review Follow-up — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Finish what the December 2026 review of the record page and the firmware could not finish at a desk: the checks that need the real phone and the real box, and the small changes that depend on what those checks show.

**Architecture:** Nothing new is built. Part A lists checks for the owner, each with what its result decides. Part B has five small changes; each waits for a named check or an owner decision, and none depends on another. Task 5 is done; Tasks 1 to 4 still wait. Everything the review could prove at a desk is already on the branch ("Where things stand").

**Tech Stack:** C++17, PlatformIO (`espressif32@7.1.3`, Arduino core 2.0.17, NimBLE-Arduino 2.5.1), Unity native tests; vanilla ES modules, Web Bluetooth, `node --test`; Python ≥ 3.11, pytest.

**Spec:** `docs/superpowers/specs/2026-10-14-power-kettle-design.md` (§4.3 firmware behaviour, §8.1 app platform). The review's decisions: `docs/superpowers/decisions/2026-10-14-m1-m2-rulings.md`, entry "2026-12-11".

## Global Constraints

- "No idle timeout, no automatic sleep of any kind" (spec §4.3). The box never switches itself off, never stops advertising and never stops streaming on its own. Task 1 changes only what the radio does in the milliseconds between two Bluetooth events; if the box is ever not findable or not streaming because of it, Task 1 is reverted.
- Sensor: accel ±16 g, gyro ±2000 °/s, both 400 Hz. At most 19 samples per packet.
- Low battery: "on below 3500 mV, off again at 3600 mV" (spec §4.3) until Task 2 changes the constants together with every document that quotes them.
- Pinned versions: `platform = espressif32@7.1.3`, `h2zero/NimBLE-Arduino@2.5.1`. Every CDN dependency is pinned to an exact version.
- Web app: no build step. The Pages workflow copies `app/` as it is and deploys from `main` only, so a change reaches the phone only after it is merged.
- Test commands: `cd app && npm test`; `cd firmware && pio test -e native`; `cd firmware && pio run -e c3`; `python -m pytest -q` (with `PYTHONPATH=.` when the package is not installed). In Chromium, not part of CI: `node tests/browser/record-page.cjs` and `node tests/browser/offline.cjs` (`tests/browser/README.md`).
- Firmware logic that can be tested without the chip lives in `firmware/lib/proto` and gets a native test.
- A statement about behaviour on the box or the phone says whether it was measured. "Builds" is not "works".

## Review Focus

Conditions no automated test here can exercise, most likely to bite first. Each names the check that covers it.

1. **Chrome on Android, real phone.** Connect must reach "Ready". The fix (one Bluetooth operation at a time) is proven only against a fake box that enforces Android's rule. → P-1. If it fails, stop there and keep the exact message.
2. **Page hidden** (screen locked, another app, a call). The recording must survive, and the file must say what happened. → P-4, P-5; the timeline of `powerkettle info` puts `hidden` / `visible` next to the gaps.
3. **Chrome closed or page reloaded mid-clip.** The clip must be offered on the next visit. → P-9, P-10.
4. **Battery near empty.** The warning must come well before the link starts to drop. → B-4, then Task 2.
5. **Radio idle between events** (Task 1). The box must stay findable within seconds and the stream must stay whole. → B-1 and B-2, repeated inside Task 1.

---

## Where things stand

The review's changes are on `main` (PR #2, merged 2026-12-11) and live on the site. Task 5 followed on branch `ccr-03015ff4-nv3s2c`. Run at a desk: 117 JS tests, 312 Python tests, 16 native firmware tests, the device build, and 168 checks in Chromium against a fake box (84 for the record page, 84 for opening without a connection; the scripts are in `tests/browser/`). **Nothing has run on the phone or on the box.**

| Area | What the review found | Now |
|---|---|---|
| Page | Connect fails on Chrome for Android: two Bluetooth operations were started at once, Android allows one | Operations go one at a time (`app/js/ble.js`). Phone: P-1 |
| Page | Reconnecting gave up after 31 s, also in the middle of a recording | Keeps trying for as long as the recording runs |
| Page | A reload, a closed tab or a download that never arrived lost the recording | Kept until the next Start ("Save again"); a safety copy in the browser's storage is offered on the next visit |
| Page | "Recording" stayed on screen while nothing arrived | Red "No data" after 3 s without samples |
| Page | Did not open without internet | After one visit with internet the phone keeps a copy of the home page and the record page (`app/sw.js`, Task 5). Phone: P-12 |
| Page | No word said "recording"; 20 px clock; disabled buttons looked active; dark-mode contrast 2.8:1; landscape unusable | One status panel, large clock, only the usable buttons shown, two columns from 760 px, contrast fixed |
| Firmware | A sensor that stopped mid-stream was never recovered | Re-initialised after 500 ms without a frame; the gap is explicit in the file |
| Firmware | Advertising stayed off if its restart failed once | Checked once a second |
| Firmware | Low-battery flag flickered around its threshold | Smoothed, on below 3500 mV, off at 3600 mV |
| Firmware | BMI160 only looked for at address 0x68 | 0x68, then 0x69 |
| Firmware | Unused push-button and deep-sleep code | Removed |
| Firmware | The radio never idles: about 6 h on the 600 mAh cell (estimate) | Task 1 |
| Tool | The file's events (screen locked, link lost) were printed nowhere | `python -m powerkettle info FILE` ends with a timeline |

Choices made without asking; say so if you want one otherwise: marker buttons appear only while a recording runs; the clock shows a grey 0:00 when idle; after a save the panel says "Ready" and the green line carries "Saved ...".

---

## Part A: checks on the phone and on the bench

Most of these are already steps of `docs/hardware/build-guide.md`; they are listed here so that each result has a consequence. Order: B-7, P-1, B-5 and P-2 come with the first power-up (build guide §7); then B-1; then the soak (B-2, P-3); the rest in any order.

### Phone

| # | Do | Pass | If not |
|---|---|---|---|
| P-1 | Build guide §7 step 5: **Connect**, choose PowerKettle | Panel says **Ready**, Battery shows mV, Link says OK | Write down the red message word for word. Nothing else matters until this works |
| P-2 | Build guide §7 steps 7 and 11: a 20 s clip, **Stop & save** | File `pk-YYYYMMDD-HHMMSS.pkraw` in Downloads; `info` says 1 run, about 400 Hz, 0 gaps | Android opens a share sheet instead of downloading: Task 4 |
| P-3 | Build guide §8 (30 min on the desk). Then 20 min with the box on the bell and the phone where it will stand | The §8 table | Gaps only at a distance: B-6 |
| P-4 | Mid-clip, lock the screen for 60 s, unlock, Stop & save | Timeline shows `hidden` then `visible`; note whether a gap or a new run lies between them | No task. The result becomes one sentence in the recording protocol (lock allowed, or not) |
| P-5 | Same, but switch to another app for 60 s; then take a call | As P-4 | As P-4 |
| P-6 | Mid-clip, slide the box OFF for 10 s, ON again, go on for 2 min | Amber **Link lost, retry N**, then **Recording** by itself; file has 2 runs | Keep the file |
| P-7 | Mid-clip, phone Bluetooth off, then on | As P-6 | Keep the file |
| P-8 | Mid-clip, walk away until the panel changes, walk back | Recording resumes by itself. Note what came first, red **No data** or amber **Link lost**, and after how many seconds | Keep the file |
| P-9 | Mid-clip, pull the page down (it must not reload). Then reload from Chrome's menu and confirm | The page offers "A recording started ... was not saved"; **Save it** gives a file `info` can read | Keep a note of what the page showed |
| P-10 | Mid-clip, swipe Chrome away. Open the record page again | Same offer as P-9 | As P-9 |
| P-11 | Battery saver on, **Start recording** | No red line "Could not keep the screen awake" | It appears, or the screen goes dark by itself: "Later" list, first item |
| P-12 | After the record page has been opened once with internet: airplane mode on, Bluetooth back on, open the record page from its bookmark, record a 20 s clip | The page opens, **Connect** reaches **Ready**, **Stop & save** gives a file | Write down what Chrome shows instead of the page |

### Bench

| # | Do | Pass | Decides |
|---|---|---|---|
| B-7 | Build guide §7 step 8: serial log while connecting | `chip id 0xD1`, `[ble] mtu 247 -> 19 samples/packet`, and a line `[ble] connection: interval ... ms` (write the interval down) | A small MTU or a missing line: stop, keep the log |
| B-5 | Build guide §7 step 6: Battery on the page against a multimeter at TP4056 OUT+ to GND | Within 50 mV | More than 50 mV apart: Task 2 |
| B-1 | **Current.** Battery full, USB unplugged, switch OFF. Multimeter on DC mA (200 mA range), one probe on each of the two wired switch terminals: the meter is now the switch. Read (a) LED blinking slowly, (b) connected, (c) recording | Expected 85 to 100 mA in all three (estimate; a fitted LED gauge adds its own few mA). If the box restarts, the meter drops too much: use its 10 A range | The baseline for Task 1. Runtime ≈ 600 mAh × 0.85 ÷ the reading |
| B-2 | Soak: build guide §8 | The §8 table | Baseline for Tasks 1 and 3 |
| B-4 | **Discharge.** From a full charge, switch ON and note the time. Every 30 min (every 10 min once it is under 3700 mV) open the record page, tap Connect if it is not connected, and write down time and Battery. Stop when the LED is dark or the box is no longer found; note that time | A list of times and mV, and the total time | Real runtime (recording draws a little more: take a tenth off); the low-battery numbers (Task 2) |
| B-3 | Optional, and only if you are at ease touching a live board. **Sensor recovery.** While recording, hold a wire between the BMI160's SDA pad and GND for 5 s. That stops the data bus and harms nothing; do not let the wire touch the 3V3 pad | The panel turns red **No data** after about 3 s, and recording goes on by itself within about 2 s of letting go; the timeline shows one gap and no new run | It does not come back: keep the serial log |
| B-6 | Only if P-3 shows gaps at a distance. A BLE scanner app shows the signal strength of PowerKettle where the phone stands, with you between phone and bell | Stronger than about −80 dBm | Weaker: move the phone or the antenna end of the C3 (build guide troubleshooting); nothing in the code |

---

## Part B: changes that wait for a check or a decision

### Task 1: Radio idle between Bluetooth events, CPU at 80 MHz

**Waits for:** B-1 and B-2 on the firmware as it is, so there is a baseline.

**Why:** The Arduino core's Bluetooth controller keeps the radio powered between two Bluetooth events (`CONFIG_BT_CTRL_SLEEP_MODE_EFF=0` in the pinned SDK). Estimated draw 85 to 100 mA, about 6 h. With the radio off between events the estimate is 35 to 42 mA while recording, roughly twice the runtime (12 to 15 h). Both figures are estimates, good to about ±30 %. This is not the box sleeping: it advertises, stays connected and streams exactly as before, and it still never turns itself off. Both changes build here (flash 524 498 bytes with Task 3 included); what the radio then does has never been observed.

**Files:**
- Modify: `firmware/platformio.ini` (`[env:c3]`)
- Modify: `firmware/src/ble_link.cpp` (after the `#include` lines)
- After a pass: `docs/hardware/build-guide.md:70` and `docs/superpowers/specs/2026-10-14-power-kettle-design.md:61` ("Roughly 6 h"), and one line in the rulings file

**Interfaces:** none; no other task uses anything from here.

- [ ] **Step 1: CPU at 80 MHz.** In `[env:c3]`, after `framework = arduino`:

```ini
; 80 MHz instead of the board's 160 MHz: the loop is idle most of the time and
; the bus clock (I2C, USB, radio) stays at 80 MHz either way. Saves a few mA.
board_build.f_cpu = 80000000L
```

- [ ] **Step 2: Build and check the flag.** Run: `cd firmware && pio run -e c3 -t clean && pio run -e c3 -v > build.log; tail -4 build.log; grep -c -- "-DF_CPU=80000000L" build.log; rm build.log`. Expected: `SUCCESS` in the tail, then `240`.
- [ ] **Step 3: Flash, repeat B-7 and B-1.** Expected: the same log lines as before; about 3 mA less. Commit (`firmware: run the CPU at 80 MHz`).
- [ ] **Step 4: Radio idle.** Add `-Wl,--wrap=esp_bt_controller_init` as a new line under `build_flags`, and in `ble_link.cpp`:

```cpp
#include <esp_bt.h>

// The Arduino core builds the Bluetooth controller with sleep_mode = 0: the radio stays powered
// between two Bluetooth events. This sets sleep_mode = 1 on the way in: radio off between
// events, timing kept on the main crystal. The box advertises, stays connected and streams as
// before, and still never switches itself off. NimBLE-Arduino owns the call to
// esp_bt_controller_init, so the linker routes it through here (see platformio.ini).
extern "C" esp_err_t __real_esp_bt_controller_init(esp_bt_controller_config_t* cfg);
extern "C" esp_err_t __wrap_esp_bt_controller_init(esp_bt_controller_config_t* cfg) {
  cfg->sleep_mode = ESP_BT_SLEEP_MODE_1;
  cfg->sleep_clock = ESP_BT_SLEEP_CLOCK_MAIN_XTAL;  // must not be NONE when sleep_mode is 1
  return __real_esp_bt_controller_init(cfg);
}
```

- [ ] **Step 5: Build and check the wrapper is linked.** Run: `pio run -e c3 && ~/.platformio/packages/toolchain-riscv32-esp/bin/riscv32-esp-elf-nm .pio/build/c3/firmware.elf | grep esp_bt_controller_init`. Expected: two lines, `__wrap_esp_bt_controller_init` and `esp_bt_controller_init`.
- [ ] **Step 6: Flash and measure.** B-7: same log lines. B-1: clearly below the Step 3 readings. A reading within 5 mA of them means the controller ignores the setting: revert Step 4 and stop here.
- [ ] **Step 7: Still findable.** Leave the box on and unconnected for 10 minutes, then tap Connect. PowerKettle is in the chooser within 5 s. Three times out of three.
- [ ] **Step 8: B-2 again.** Pass: the §8 table (1 run, 0 gaps, 396 to 404 Hz).
- [ ] **Step 9: Record the result.** All of 6 to 8 pass: replace "Roughly 6 h" in the two documents with 600 mAh × 0.85 ÷ the measured mA, add a rulings line with the readings, commit (`firmware: radio off between Bluetooth events`). Any of them fails: `git revert` the Step 4 commit and add a rulings line saying which check failed.

### Task 2: Battery numbers from the discharge log

**Waits for:** B-4 (list of times and mV) and B-5 (page against multimeter).

**Files:**
- Modify: `firmware/lib/proto/battery.h`, `firmware/src/config.h:35-38`, `firmware/src/board.cpp:15-19`
- Test: `firmware/test/test_proto/test_main.cpp`
- Documents that quote the numbers: spec lines 88 and 197; `docs/hardware/build-guide.md` lines 370-372, 420 and the troubleshooting row "LED blinks fast"

**Interfaces:**
- Produces: `constexpr uint16_t pk::battery_mv_from_pin(uint32_t pin_mv, uint16_t scale_permille)`: battery voltage from the voltage at the ADC pin (the divider halves it), times `scale_permille / 1000`, rounded to the nearest mV. `constexpr uint16_t kBatteryScalePermille` in `config.h`.

**Rules for the numbers:**
- Scale: only if B-5 is more than 50 mV apart. `kBatteryScalePermille = round(1000 × multimeter_mV ÷ page_mV)`. Outside 900 to 1100 the divider is wrong (build guide troubleshooting "Battery mV reads about double or half"), not the scale.
- Thresholds: `kLowBatteryMv` = the reading 30 minutes before the box stopped in B-4, corrected by the scale, rounded up to the next 50 mV, never below 3500. `kLowBatteryClearMv = kLowBatteryMv + 100`.

- [ ] **Step 1: Write the failing test** in `test_main.cpp`, and add it to the `RUN_TEST` list:

```cpp
void test_battery_mv_from_pin() {
  TEST_ASSERT_EQUAL_UINT16(4000, pk::battery_mv_from_pin(2000, 1000));
  TEST_ASSERT_EQUAL_UINT16(4100, pk::battery_mv_from_pin(2000, 1025));
  TEST_ASSERT_EQUAL_UINT16(3626, pk::battery_mv_from_pin(1850, 980));
  TEST_ASSERT_EQUAL_UINT16(0, pk::battery_mv_from_pin(0, 1025));
}
```

- [ ] **Step 2: Run it.** `cd firmware && pio test -e native`. Expected: compile error, `battery_mv_from_pin` is not a member of `pk`.
- [ ] **Step 3: Implement** `battery_mv_from_pin` in `battery.h`; `read_battery_mv()` in `board.cpp` returns `pk::battery_mv_from_pin(sum / 16, kBatteryScalePermille)`; set the three constants in `config.h` by the rules above (`kBatteryScalePermille = 1000` when B-5 passed).
- [ ] **Step 4: Run the tests and the build.** `pio test -e native` → 17 test cases, 17 succeeded. `pio run -e c3` → `SUCCESS`.
- [ ] **Step 5: Update every quote of the two thresholds** (list under Files). Run: `grep -rn "3500\|3600" docs firmware/src` and read each hit.
- [ ] **Step 6: Commit** (`firmware: battery scale and low-battery thresholds from the discharge log`), with the B-4 and B-5 numbers in the message.

### Task 3: Loop watchdog

**Status 2026-12-27:** steps 1 and 2 are done (asked for by the owner, ahead of B-2). Steps 3 and 4 need the box and are still to do.

**Waits for:** B-2 passing on the firmware that will stay (after Task 1 is settled).

**Why:** If `loop()` ever hangs, the box looks connected and sends nothing until it is switched off and on. With the watchdog the chip restarts after 5 s (`CONFIG_ESP_TASK_WDT_TIMEOUT_S=5`, `CONFIG_ESP_TASK_WDT_PANIC=y` in the pinned SDK), the page reconnects by itself and the recording goes on as a new run. `enableLoopWDT()` exists in the pinned core (`cores/esp32/esp32-hal.h`).

**Files:**
- Modify: `firmware/src/main.cpp` (last line of `setup()`), spec §4.3 (one more item in "Self-recovery")

**Interfaces:** none.

- [ ] **Step 1: Add the call** as the last line of `setup()`, not the first: `setup()` is not fed, and a slow start must not turn into a restart loop.

```cpp
  enableLoopWDT();  // restart the chip if loop() stops coming round for 5 s
```

- [ ] **Step 2: Build.** `pio run -e c3` → `SUCCESS`.
- [ ] **Step 3: Prove it bites, with a throwaway build.** Add `if (millis() > 30000) for (;;) {}` as the first line of `loop()`, flash, open the serial log (reopen it if the restart closes it). Expected: about 35 s after power-up the box restarts and `[boot] Power Kettle` appears again, every 35 s; a line `Task watchdog got triggered` may come before it. Remove the line. Do not commit it.
- [ ] **Step 4: Flash the real build, B-2 again.** Pass: the §8 table, and no `[boot] Power Kettle` line in the serial log after the first one.
- [ ] **Step 5: Commit** (`firmware: restart if the main loop hangs`) with the spec line.

### Task 4: Saving on the phone

**Waits for:** P-2, and the owner's taste. Only needed if Android opens a share sheet on Stop & save. (Expected: it does not. Chrome's share list has no place for `.pkraw`, so the page downloads.)

**Files:**
- Modify: `app/js/record-page.js` (`saveFile`), `app/js/format.js` (`savedText`), `docs/hardware/recording-protocol.md` §6
- Test: `app/test/view.test.mjs`

**Interfaces:**
- Consumes: `savedText(name, sizeBytes, durationS)` → `"Saved NAME (N kB). Clip length m:ss. Not in Downloads? Tap Save again."`

Two outcomes; the owner picks one:

- **(a) "I want it in Downloads."** `saveFile(file)` loses its share branch: it calls `download(file)` and returns `true`. No test changes; `savedText` stays.
- **(b) "The share sheet is what I want"** (it can send straight to Drive). `saveFile` returns `"shared"`, `"downloaded"` or `false`; `savedText` gets a fourth parameter `how` and, for `"shared"`, ends with `Did not arrive? Tap Save again.`

- [ ] **Step 1 (b only): Write the failing test** in `view.test.mjs`:

```js
test("savedText: after a share the hint does not talk about Downloads", () => {
  assert.equal(savedText("pk-20261211-090000.pkraw", 123456, 200, "shared"),
    "Saved pk-20261211-090000.pkraw (121 kB). Clip length 3:20. Did not arrive? Tap Save again.");
});
```

- [ ] **Step 2 (b only): Run it.** `cd app && npm test`. Expected: this test fails on the last sentence.
- [ ] **Step 3: Implement** the chosen outcome.
- [ ] **Step 4: Run** `npm test` → all pass. On the phone: P-2 again.
- [ ] **Step 5: Update** recording protocol §6 if the wording changed. Commit.

### Task 5: The record page opens without a connection

**Done** (2026-12-11). The owner's decision: internet is there 99 % of the time, but the page must work through cuts and in a place without internet. Spec §8.1 already wants the finished app "fully offline after first load"; this does it for the home page and the record page now. Its price: a service worker stays installed on the phone, and with a weak signal the page stays one version behind until an opening where the server answers within 3 s. What changed against the list below while building is in the decisions file, entry "2026-12-11: the pages open without internet".

**Files:**
- Create: `app/sw.js`
- Modify: `app/js/record-page.js` (one line before the final `render()`)
- Test: `app/test/offline.test.mjs`

**Interfaces:** none.

**Decisions, as built:**
- Cache name `powerkettle-pages-v1`. Handled files: `./`, `index.html`, `record.html`, `css/base.css` and every file in `app/js/`, also when the address carries a query or a fragment. Everything else (`flash.html`, the flasher library, firmware downloads) goes to the network as before; the one exception is the flash page's style sheet, which is a kept file.
- The stored files are always one complete set: `cache.addAll` on a list of `Request`s, all or nothing.
- Install: fetch the set with `cache: "reload"`, then `skipWaiting()`. No `clients.claim()`: nothing needs it.
- Opening or reloading a page: first try to replace the whole set from the network (`cache: "no-cache"`), for at most `NETWORK_WAIT_MS = 3000`; answers that come later are dropped. Then answer from the stored set. Scripts and CSS are always answered from the stored set, so the two pages never mix old and new files.
- Stored files are handed out marked `Cache-Control: no-store`. Without it Chromium reuses its own copy of a script for the ten minutes the server allows, without asking the worker, and a reload after an update runs old scripts with the new page.
- If the browser refuses storage, the request goes to the network as before.
- The worker never reloads a page. An update shows the next time the page is opened.
- Registration: `navigator.serviceWorker?.register("sw.js").catch((err) => console.warn("no offline support", err));`
- Guards for later changes, added after the final review: the tests compare the worker's list with what the two pages really load and check the registration line; the Pages workflow runs `npm test` before it publishes.

- [x] **Step 1: Write the failing tests** (`offline.test.mjs`; run `sw.js` with `node:vm` against a pretend cache, network and clock):
  - the list in `sw.js` equals what the two pages load, followed through HTML, CSS and scripts (a loaded file that is not listed fails here, and so does a listed file that no page loads);
  - the two pages load nothing from outside the site's folder, and every file they load is there;
  - the record page registers `sw.js`; the Pages workflow runs `npm test` before it publishes;
  - install stores every file; with one file failing it stores nothing;
  - offline, a navigation is answered from the stored set;
  - online, a navigation replaces the whole set before it answers;
  - with a network slower than 3 s, the stored set answers after 3 s and is unchanged;
  - a stored file is handed out as `no-store`, with its type;
  - a page address with a query or a fragment is answered like the page;
  - a GET that is not in the list is not handled; nor is anything but GET;
  - when the browser refuses storage, the page loads from the network.
- [x] **Step 2: Run them.** `cd app && npm test`. Expected: `offline.test.mjs` fails as a whole, `sw.js` does not exist.
- [x] **Step 3: Implement** `app/sw.js` (about 70 lines) and the registration line.
- [x] **Step 4: Run** `npm test` → all pass (117).
- [x] **Step 5: Check in a browser.** Done in Chromium against a local server that answers like GitHub Pages (same path, ten-minute cache header, ETag, gzip): 84 checks, `tests/browser/offline.cjs`. Among them: after one visit, with the browser closed and no connection, the page opens, connects to a fake box, records and saves a file Python reads; an update shows at the first open with a connection, also one that adds a script; an update with a file missing, or a server slower than 3 s, leaves the stored page whole; an `sw.js` that only unregisters takes the worker away, and a repaired one replaces a broken worker. On the phone: P-12 after the merge.
- [x] **Step 6: Commit** (`app: the record page opens without a connection`); two troubleshooting rows in the build guide ("Record page does not open without internet", "The page looks old after an update").

---

## Later (no task yet; each needs a reason first)

- **Screen lock refused** (P-11 shows the red line): a banner that stays while recording, instead of a line the next message replaces.
- **Gaps with a connection interval near 50 ms** in the B-7 log: ask the phone for 15 to 30 ms (`NimBLEServer::updateConnParams`).
- **Lower transmit power, 2M PHY**: only if B-6 shows a strong signal; worth about 10 minutes of runtime.
- **A file cut short by a failed copy** is refused whole by `powerkettle.rawlog.read_rawlog` (`tests/test_rawlog.py::test_truncated_rejected`). The page itself only writes whole records, so this needs a damaged transfer to happen. If it ever does: read up to the last whole record and warn.
- **Firmware build in the file**: the file does not say which firmware made it.
- **The worker's list of files as a file of its own**, fetched with each refresh: adding or removing a file would then need no new worker, and the two limits around such updates (decisions file, 2026-12-11) would go. Worth it before changes that add files often, or if a limit ever bites.
- **Ask the browser to keep the site's storage** (`navigator.storage.persist()`): only if the phone's copy of the pages or a safety copy of a recording ever goes missing.
- **A page whose scripts did not load** still shows "Not connected" and Connect, which then does nothing. The HTML could start with the button hidden.
- **Which version is this?** A build id in the Details card, so that "looks old" can be told from "is old".
- **Unknown status version**: shows "Bad status packet skipped" once a second instead of one clear line.
- **Battery value after a link loss** keeps its last reading without saying it is old.

## Self-review notes

- Spec §4.3 "no automatic sleep": Task 1 is the only task near it; its Step 7 and the Global Constraints line guard it.
- Every task names the check it waits for (Task 5: done); no task depends on another task's code.
- Not verified here and said so where it matters: the 35 to 45 mA estimate (Task 1), the 5 s restart (Task 3), Chrome's behaviour with a hidden page (P-4, P-5), the share sheet (Task 4).
