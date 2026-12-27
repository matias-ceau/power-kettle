// Record page controller: wires KettleBle -> Recorder -> DOM. Pure helpers live in format.js.
import { KettleBle, RECONNECT_DELAYS_MS } from "./ble.js";
import { Journal, openStore } from "./journal.js";
import { Recorder } from "./recorder.js";
import { decodeStatus, encodeCommand } from "./protocol.js";
import {
  MARKERS, StreamingWatch, batteryView, buildMeta, controls, formatDuration, foundView, isChooserCancel, isLowBattery,
  isTruncatedStatus, lastMarkerText, linkView, measuredRateHz, pkrawFilename, savedText, statusView,
} from "./format.js";

const $ = (id) => document.getElementById(id);
const el = {
  btMissing: $("bt-missing"), lowBattery: $("low-battery"), mtuSmall: $("mtu-small"), notStreaming: $("not-streaming"),
  status: $("status"), connState: $("conn-state"), connect: $("connect"),
  start: $("start"), stop: $("stop"), message: $("message"),
  markersCard: $("markers-card"), lastMarker: $("last-marker"),
  markers: $("markers"), markerForm: $("marker-free"), markerText: $("marker-text"), markerAdd: $("marker-add"),
  battery: $("r-battery"), link: $("r-link"), samples: $("r-samples"), rate: $("r-rate"),
  gaps: $("r-gaps"), runs: $("r-runs"), dropped: $("r-dropped"), duration: $("r-duration"),
};

const STOP_WRITE_TIMEOUT_MS = 2000;
const START_WRITE_TIMEOUT_MS = 10000; // Stop is off meanwhile, so a write that never ends must not hold it
const STATUS_READ_PERIOD_MS = 1000;
const JOURNAL_PERIOD_MS = 1000; // about this much of a recording is lost if the page dies
const JOURNAL_LATE_MS = 1500;   // the timer is late (a hidden page's timers are): packets take over
const phoneNow = () => performance.timeOrigin + performance.now();

const ble = new KettleBle();
let recorder = null;      // exists from Start until the next Start: kept after saving, to save again
let recording = false;    // streaming in progress (false after Stop)
let saveStarted = false;  // a download or share of the stopped recording was started
let starting = false;     // Start was tapped, `start` is being written: the previous recording is still kept
let saving = false;       // Stop & save or Save again is at work (stop being written, share sheet open)
let fileName = null;      // chosen at the first save, so that saving again writes the same name
let startedAt = 0;        // performance.now() at Start
let stoppedAt = 0;
let linkState = "disconnected"; // disconnected | connecting | connected | reconnecting
let reconnectAttempt = 0; // view only: number of the automatic reconnect attempt in progress
let lastMarker = null;    // view only: {text, atS} of the last marker in this clip
let lastStatus = null;
let wakeLock = null;
let ticker = null;
let statusTruncated = false; // status notifications arrive cut short (ATT MTU 23)
let statusPoll = null;       // reads the full status once a second while statusTruncated
const streamWatch = new StreamingWatch();

// Safety copy of the recording in progress (see journal.js). Its failures never stop a recording.
let journalId = null;     // the current recording's id in the safety copy
let journalTimer = null;
let journalAt = 0;        // performance.now() of the last hand-over to the safety copy
let journalWarned = false;
const savedBoxes = new Set(); // offers of recordings that the next Start removes from the safety copy
const journal = new Journal(openStore(), (err) => {
  console.warn("safety copy failed", err);
  if (journalWarned || !recording) return;
  journalWarned = true;
  say("No safety copy on this phone (browser storage failed). Keep this page open until the file is saved.", "error");
}, navigator.locks ?? null);

/** Hands the records added since the last call to the safety copy. */
function journalFlush() {
  if (!recorder || journalId === null) return;
  journalAt = performance.now();
  journal.add(recorder.takeNew());
  journal.flush(Date.now());
}

/** tone: "" (neutral), "error" or "ok". */
function say(text, tone = "") {
  el.message.textContent = text;
  el.message.classList.toggle("error", tone === "error");
  el.message.classList.toggle("ok", tone === "ok");
}

const hasBluetooth = !!navigator.bluetooth;
el.btMissing.hidden = hasBluetooth;

// ---- rendering -------------------------------------------------------------------------------

function setText(node, text) {
  if (node.textContent !== text) node.textContent = text; // avoid needless live-region chatter
}

function render() {
  const stats = recorder?.stats;
  const stalled = recording && linkState === "connected" && streamWatch.stalled(performance.now());
  const unsaved = recorder !== null && !recording && !saveStarted; // stopped, no save started yet
  const view = statusView({ hasBluetooth, linkState, recording, unsaved, stalled, attempt: reconnectAttempt });
  el.status.dataset.tone = view.tone;
  setText(el.connState, view.title);

  // Only the buttons that apply now are shown; `disabled` is set too, the click handlers rely on it.
  const can = controls({ hasBluetooth, linkState, hasRecording: recorder !== null, recording, saveStarted, saving, starting });
  el.connect.hidden = !can.connectShown;
  el.connect.disabled = !can.connect;
  setText(el.connect, can.connectLabel);
  el.start.hidden = !can.start;
  el.start.disabled = !can.start;
  el.stop.hidden = !can.stopShown;
  el.stop.disabled = !can.stop;
  setText(el.stop, can.stopLabel);
  el.stop.classList.toggle("danger", recording); // red only while it ends a recording
  el.stop.classList.toggle("primary", unsaved);  // saving is the next thing to do
  el.markersCard.hidden = !can.mark || stalled;  // no data to mark: keep Stop & save close
  for (const b of el.markers.querySelectorAll("button")) b.disabled = !can.mark;
  el.markerAdd.disabled = !can.mark;
  setText(el.lastMarker, lastMarkerText(lastMarker));
  // No pull-to-refresh while recording: it is the easiest way to reload the page by accident.
  document.documentElement.style.overscrollBehaviorY = recording ? "contain" : "";

  const battery = batteryView(lastStatus);
  setText(el.battery, battery.text);
  el.battery.dataset.tone = battery.tone;
  // Reconnecting gives up after a fixed number of attempts only while no recording is running.
  const maxAttempts = recording ? 0 : RECONNECT_DELAYS_MS.length;
  const link = linkView({ linkState, recording, gaps: stats?.gaps ?? 0, attempt: reconnectAttempt, maxAttempts });
  setText(el.link, link.text);
  el.link.dataset.tone = link.tone;
  el.lowBattery.hidden = !isLowBattery(lastStatus);
  el.mtuSmall.hidden = !statusTruncated;
  el.notStreaming.hidden = !stalled;
  el.samples.textContent = stats ? String(stats.samples) : "0";
  el.rate.textContent = stats && stats.runDurationS > 0 ? measuredRateHz(stats.runSamples, stats.runDurationS).toFixed(1) : "-";
  el.gaps.textContent = stats ? String(stats.gaps) : "0";
  el.runs.textContent = stats ? String(stats.runs) : "0";
  el.dropped.textContent = stats?.lastStatus ? String(stats.lastStatus.dropped) : "-";
  // The clock runs while recording and stands still until a save of the clip was started.
  const elapsedMs = recording ? performance.now() - startedAt : unsaved ? stoppedAt - startedAt : 0;
  setText(el.duration, formatDuration(elapsedMs / 1000));
}

const elapsedS = () => (performance.now() - startedAt) / 1000;

// ---- wake lock -------------------------------------------------------------------------------

async function acquireWakeLock() {
  if (!("wakeLock" in navigator) || wakeLock) return;
  try {
    wakeLock = await navigator.wakeLock.request("screen");
    wakeLock.addEventListener("release", () => { wakeLock = null; });
  } catch (err) {
    console.warn("wake lock unavailable", err);
    say("Could not keep the screen awake; keep the phone unlocked.", "error");
  }
}

async function releaseWakeLock() {
  const lock = wakeLock;
  wakeLock = null;
  try { await lock?.release(); } catch { /* already released */ }
}

document.addEventListener("visibilitychange", () => {
  if (!recording) return;
  const visible = document.visibilityState === "visible";
  // Written to the file: a gap or a new run can then be put down to the screen having been
  // locked or Chrome having been in the background, rather than to the phone being too far away.
  logEvent({ e: visible ? "visible" : "hidden" });
  if (visible) acquireWakeLock();
  else journalFlush(); // hidden is the last moment a page can count on before it may be discarded
});
window.addEventListener("pagehide", journalFlush);

// ---- BLE events ------------------------------------------------------------------------------

function logEvent(obj) {
  recorder?.event(obj, phoneNow());
}

ble.addEventListener("imu", (e) => {
  if (!recording) return;
  streamWatch.data(performance.now());
  try {
    recorder.onImu(e.detail.bytes, e.detail.phoneMs);
  } catch (err) {
    console.warn("bad IMU packet", err);
    say(`Bad IMU packet skipped: ${err.message}`, "error");
  }
  // Chrome runs the timers of a hidden page late (once a minute after five minutes). Packets still
  // arrive on time, so they keep the safety copy up to date when the timer does not.
  if (performance.now() - journalAt >= JOURNAL_LATE_MS) journalFlush();
});

/**
 * At the default ATT MTU the 28-byte status notification is cut to 20 bytes. Then show a warning
 * and read the status characteristic once a second instead (GATT long reads are not MTU-limited).
 */
function setStatusTruncated(on) {
  if (on === statusTruncated) return;
  statusTruncated = on;
  clearInterval(statusPoll);
  statusPoll = on
    ? setInterval(() => ble.readStatus().catch((err) => console.warn("status read failed", err)), STATUS_READ_PERIOD_MS)
    : null;
  render();
}

ble.addEventListener("status", (e) => {
  const { bytes, phoneMs, source } = e.detail;
  if (source === "notify") setStatusTruncated(isTruncatedStatus(bytes));
  if (isTruncatedStatus(bytes)) return; // not decodable; the 1 s reads supply full statuses
  try {
    if (recording) recorder.onStatus(bytes, phoneMs); // validates, then logs
    lastStatus = decodeStatus(new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength));
  } catch (err) {
    console.warn("bad status packet", err);
    // Not while a stopped recording is held: the message line then carries the result of the save.
    if (recording || !recorder) say(`Bad status packet skipped: ${err.message}`, "error");
  }
  if (!recording) render();
});

// Every reconnect during a recording, automatic or manual, logs {"e":"reconnect"} then
// {"e":"start"}: ble.js re-sends start on its own retries and emits "restarted"; after a manual
// Connect the page sends start itself.
// The link's own progress is shown in the status panel (title and Link). The message line is for
// what the owner did (start, stop, save), so a reconnect in the background never replaces the
// result of a save.
ble.addEventListener("connected", async (e) => {
  linkState = "connected";
  reconnectAttempt = 0;
  if (recorder && recording) {
    logEvent({ e: "reconnect" });
    streamWatch.started(performance.now()); // samples are due again; the last ones are from before the drop
    let resumed = true;
    if (!e.detail.reconnect) {
      // Manual reconnect: ble.js only resumes the stream on its own retries.
      try { await ble.send(encodeCommand("start")); logStarted(); } catch (err) { resumed = false; say(`Could not resume: ${err.message}`, "error"); }
    }
    if (resumed) say("Reconnected. Recording goes on; the seconds without a link are missing.");
  } else if (!recorder) {
    say("");
  }
  render();
});

ble.addEventListener("restarted", () => {
  if (recorder && recording) logStarted();
});

ble.addEventListener("disconnected", (e) => {
  linkState = e.detail.willRetry ? "reconnecting" : "disconnected";
  reconnectAttempt = 0;
  setStatusTruncated(false); // MTU is per connection; the next notification decides again
  if (recorder && recording) {
    logEvent({ e: "disconnect" });
    if (e.detail.willRetry) say("Bring the phone closer, or check that the box is still on.", "error");
  }
  render();
});

ble.addEventListener("reconnecting", (e) => {
  reconnectAttempt = e.detail.attempt; // shown in the status panel
  render();
});

// Never during a recording (ble.js keeps trying then): only with no recording, or after Stop.
ble.addEventListener("gaveup", () => {
  linkState = "disconnected";
  reconnectAttempt = 0;
  if (recording) say("Could not reconnect. Tap Reconnect to go on, or Stop & save to keep what you have.", "error");
  else if (!recorder) say("Could not reconnect.", "error");
  render();
});

// ---- actions ---------------------------------------------------------------------------------

el.connect.addEventListener("click", async () => {
  linkState = "connecting";
  if (el.message.classList.contains("error")) say(""); // an earlier error; the result of a save stays
  render();
  try {
    await ble.connect();
  } catch (err) {
    linkState = "disconnected";
    if (!isChooserCancel(err)) say(`Connect failed: ${err.message}`, "error");
    render();
  }
});

/** Logs a `start` that was just written and watches that samples follow it. */
function logStarted() {
  logEvent({ e: "start" });
  streamWatch.started(performance.now());
}

el.start.addEventListener("click", async () => {
  if (saving || recording || (recorder && !saveStarted)) return;
  // The previous recording (a save of it was started) is let go only once the new one is running.
  const previous = { recorder, saveStarted, fileName, startedAt, journalId };
  recorder = new Recorder(buildMeta(navigator.userAgent));
  saveStarted = false;
  fileName = null;
  journalId = null; // nothing of the new recording goes to the safety copy before its own begin()
  recording = true; // before the await: a second tap must not create another Recorder
  starting = true;
  startedAt = performance.now();
  lastMarker = null;
  say("");
  logEvent({ e: "start" });
  render();
  try {
    // Notifications are already enabled by ble.connect(); only now is `start` written.
    await withTimeout(ble.send(encodeCommand("start")), START_WRITE_TIMEOUT_MS);
  } catch (err) {
    ble.send(encodeCommand("stop")).catch(() => {}); // should the start still get through
    ({ recorder, saveStarted, fileName, startedAt, journalId } = previous);
    recording = false;
    starting = false;
    say(`Could not start: ${err.message}`, "error");
    render();
    return;
  }
  starting = false;
  streamWatch.started(performance.now());
  acquireWakeLock();
  // The previous recording is let go now, in the safety copy too (a save of it was started).
  for (const box of savedBoxes) box.remove();
  savedBoxes.clear();
  journalId = Date.now();
  journal.begin(journalId);
  navigator.storage?.persist?.().catch(() => {}); // ask the browser not to evict the copy when storage is short
  journalFlush();
  journalTimer = setInterval(journalFlush, JOURNAL_PERIOD_MS);
  ticker = setInterval(render, 250);
  render();
});

function withTimeout(promise, ms) {
  return Promise.race([promise, new Promise((_, rej) => setTimeout(() => rej(new Error("timed out")), ms))]);
}

async function stopStreaming() {
  recording = false;
  stoppedAt = performance.now();
  clearInterval(ticker);
  ticker = null;
  streamWatch.stop();
  recorder.event({ e: "stop" }, phoneNow());
  clearInterval(journalTimer);
  journalTimer = null;
  journalFlush();
  journal.end();
  releaseWakeLock();
  // Always call send(): it records the stop intent even when the link is down, so a pending
  // reconnect will not resume streaming. The write itself only succeeds while connected.
  try { await withTimeout(ble.send(encodeCommand("stop")), STOP_WRITE_TIMEOUT_MS); } catch (err) { console.warn("stop not delivered", err); }
}

function download(file) {
  const url = URL.createObjectURL(file);
  const a = document.createElement("a");
  a.href = url;
  a.download = file.name;
  document.body.append(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 10000);
}

/**
 * Returns true once the file was handed over (share accepted, or download asked for), false if the
 * user cancelled. Handed over is all the page can know: a download gives no sign of completing.
 */
async function saveFile(file) {
  if (navigator.canShare?.({ files: [file] })) {
    try {
      await navigator.share({ files: [file], title: file.name });
      return true;
    } catch (err) {
      if (err.name === "AbortError") return false;
      console.warn("share failed, downloading instead", err);
    }
  }
  download(file);
  return true;
}

// "Stop & save" while recording; afterwards the same button saves the kept recording (again).
el.stop.addEventListener("click", async () => {
  if (saving || starting || !recorder) return;
  saving = true; // status notifications keep calling render(): the button must stay off meanwhile
  render();
  try {
    if (recording) await stopStreaming();
    fileName ??= pkrawFilename(new Date());
    const file = new File([recorder.bytes()], fileName, { type: "application/octet-stream" });
    if (await saveFile(file)) {
      // The recording stays until the next Start: if the file did not arrive, it can be saved again.
      saveStarted = true;
      if (journalId !== null) journal.markSaved(journalId, fileName);
      say(savedText(fileName, file.size, (stoppedAt - startedAt) / 1000), "ok");
    } else {
      say(saveStarted ? "Not saved again." : "Not saved yet. Tap Save file to try again.", "error");
    }
  } catch (err) {
    say(`Save failed: ${err.message}. Tap ${saveStarted ? "Save again" : "Save file"} to try again.`, "error");
  } finally {
    saving = false;
  }
  render();
});

function addMarker(text) {
  if (!recording || !text) return;
  recorder.marker(text, phoneNow());
  lastMarker = { text, atS: elapsedS() };
  render();
}

function flash(button) {
  button.classList.add("flash");
  setTimeout(() => button.classList.remove("flash"), 400);
}

for (const label of MARKERS) {
  const b = document.createElement("button");
  b.type = "button";
  b.textContent = label;
  b.addEventListener("click", () => { addMarker(label); flash(b); });
  el.markers.append(b);
}

el.markerForm.addEventListener("submit", (e) => {
  e.preventDefault();
  const text = el.markerText.value.trim();
  if (!text) return;
  addMarker(text);
  flash(el.markerAdd);
  el.markerText.value = "";
});

// ---- recordings found in the safety copy --------------------------------------------------------

/** Offers a recording an earlier visit left in the safety copy: save it (again) or discard it. */
function offerFound(s) {
  const view = foundView(s, new Date(s.startedMs).toLocaleString());
  const box = document.createElement("div");
  box.className = view.tone === "warn" ? "banner found" : "card found";
  const text = document.createElement("p");
  text.textContent = view.text;
  const save = document.createElement("button");
  save.type = "button";
  save.textContent = view.saveLabel;
  const discard = document.createElement("button");
  discard.type = "button";
  discard.textContent = "Discard";
  let saved = s.saved;
  if (saved) savedBoxes.add(box);
  save.addEventListener("click", async () => {
    save.disabled = true;
    try {
      const bytes = await journal.read(s.id);
      if (!bytes) throw new Error("the safety copy could not be read");
      if (await saveFile(new File([bytes], view.name, { type: "application/octet-stream" }))) {
        journal.markSaved(s.id, view.name);
        saved = true;
        savedBoxes.add(box); // the next Start lets it go
        const after = foundView(s, "", true);
        text.textContent = after.text;
        save.textContent = after.saveLabel;
        box.className = "card found";
      }
    } catch (err) {
      text.textContent = `Save failed: ${err.message}.`;
    }
    save.disabled = false;
  });
  discard.addEventListener("click", () => {
    const question = saved
      ? `Remove the browser's copy of ${view.name}? The file you saved stays.`
      : "Delete this recording? It has not been saved.";
    if (!confirm(question)) return;
    journal.discard(s.id);
    savedBoxes.delete(box);
    box.remove();
  });
  const row = document.createElement("div");
  row.className = "row";
  row.append(save, discard);
  box.append(text, row);
  el.btMissing.before(box);
}

journal.list().then((found) => found.forEach(offerFound));

window.addEventListener("beforeunload", (e) => {
  if (recorder && !saveStarted) e.preventDefault(); // a recording no save was started for
});

// From the next visit on, this page and the home page open without a connection (see ../sw.js).
navigator.serviceWorker?.register("sw.js").catch((err) => console.warn("no offline support", err));

render();
