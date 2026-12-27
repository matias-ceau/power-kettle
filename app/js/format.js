// Pure helpers for the record page (no DOM, no BLE) so they can be unit-tested in node.
import { STATUS_BYTES } from "./protocol.js";

export const MARKERS = Object.freeze([
  "snatch L", "snatch R", "swing 2H", "swing L", "swing R", "rest", "overhead hold", "table lift",
]);

const LOW_BATTERY_FLAG = 0b10;
const NO_DATA_TIMEOUT_MS = 3000; // the firmware brings a sensor that stopped back in about 2 s

const pad = (n, w = 2) => String(n).padStart(w, "0");

/** `pk-YYYYMMDD-HHMMSS.pkraw` in the phone's local time. */
export function pkrawFilename(d) {
  const date = `${d.getFullYear()}${pad(d.getMonth() + 1)}${pad(d.getDate())}`;
  const time = `${pad(d.getHours())}${pad(d.getMinutes())}${pad(d.getSeconds())}`;
  return `pk-${date}-${time}.pkraw`;
}

/** m:ss, or h:mm:ss from one hour up. */
export function formatDuration(seconds) {
  const total = Math.max(0, Math.floor(seconds));
  const h = Math.floor(total / 3600);
  const m = Math.floor((total % 3600) / 60);
  const s = total % 60;
  return h > 0 ? `${h}:${pad(m)}:${pad(s)}` : `${m}:${pad(s)}`;
}

export function measuredRateHz(samples, elapsedS) {
  return elapsedS > 0 ? samples / elapsedS : 0;
}

export function buildMeta(userAgent, now = new Date()) {
  return { app: "powerkettle-record", v: 1, ua: userAgent, created: now.toISOString() };
}

export function isLowBattery(status) {
  return status != null && (status.flags & LOW_BATTERY_FLAG) !== 0;
}

/**
 * True when Connect failed only because the owner closed the device chooser, which needs no
 * message. Chrome reports that as a NotFoundError, but it uses the same name when the chosen
 * device has no PowerKettle service and when the computer has no Bluetooth adapter. Those must be
 * shown, so the text decides; if Chrome ever rewords it, a cancel shows a harmless message.
 */
export function isChooserCancel(err) {
  return err?.name === "NotFoundError" && /cancel/i.test(err.message ?? "");
}

/**
 * True for a status notification cut short by a too-small Bluetooth MTU. A notification carries
 * at most MTU - 3 bytes: 20 of the 28 at the default MTU of 23, another length at other small MTUs.
 */
export function isTruncatedStatus(bytes) {
  return bytes.length < STATUS_BYTES;
}

/**
 * Notices samples that stop arriving while the link is up. The cause can be the box (it ignored
 * `start`, or its sensor gives nothing) or a link that is dying and not yet reported lost; the
 * page's answer is the same. Stalled: no IMU packet for more than 3 s after a start or a packet.
 */
export class StreamingWatch {
  #since = null; // ms of the last start or packet; null when not watching

  started(nowMs) {
    this.#since = nowMs;
  }

  data(nowMs) {
    if (this.#since !== null) this.#since = nowMs;
  }

  stop() {
    this.#since = null;
  }

  stalled(nowMs) {
    return this.#since !== null && nowMs - this.#since > NO_DATA_TIMEOUT_MS;
  }
}

// ---- view text for the record page (pure, so the wording is unit-tested) ---------------------

/**
 * Which buttons are usable and what they say. The page shows a button only while it is usable
 * (Connect also while connecting, disabled). A stopped recording is kept until the next Start so
 * that it can be saved again: the page cannot see whether a download arrived. A new recording may
 * only begin once a save of the previous one was started, and never while a save is in progress.
 * While a start is being written (`starting`) the page still holds both recordings: no save then.
 */
export function controls({ hasBluetooth, linkState, hasRecording, recording, saveStarted, saving = false, starting = false }) {
  const stopped = hasRecording && !recording;
  return {
    connect: hasBluetooth && linkState === "disconnected",
    connectShown: hasBluetooth && (linkState === "disconnected" || linkState === "connecting"),
    connectLabel: linkState === "connecting" ? "Connecting..." : recording ? "Reconnect" : "Connect",
    start: linkState === "connected" && !recording && !saving && (!hasRecording || saveStarted),
    stop: hasRecording && !saving && !starting,
    stopShown: hasRecording,
    stopLabel: !stopped ? "Stop & save" : saveStarted ? "Save again" : "Save file",
    mark: recording,
  };
}

/**
 * The one-line state shown large at the top of the record page, and its tone:
 * idle (grey), ok (green), rec (recording), warn (amber), bad (red).
 */
export function statusView({ hasBluetooth = true, linkState, recording, unsaved, stalled = false, attempt = 0 }) {
  if (!hasBluetooth) return { tone: "bad", title: "No Web Bluetooth" };
  if (recording) {
    if (linkState === "connected") return stalled ? { tone: "bad", title: "No data" } : { tone: "rec", title: "Recording" };
    // No "of N": while a recording runs the reconnect attempts never end.
    if (linkState === "reconnecting") return { tone: "warn", title: attempt ? `Link lost, retry ${attempt}` : "Link lost, retrying" };
    return { tone: "bad", title: "Link lost" };
  }
  if (unsaved) return { tone: "warn", title: "Stopped, not saved" };
  if (linkState === "connecting") return { tone: "idle", title: "Connecting..." };
  if (linkState === "connected") return { tone: "ok", title: "Ready" };
  if (linkState === "reconnecting") return { tone: "warn", title: "Reconnecting..." };
  return { tone: "idle", title: "Not connected" };
}

/**
 * Short link-health word for the glance row: OK, n gaps, Retry n, Lost. maxAttempts is the number
 * of attempts after which reconnecting gives up; 0 while a recording runs, when it never does.
 */
export function linkView({ linkState, recording, gaps = 0, attempt = 0, maxAttempts = 0 }) {
  if (linkState === "connected") {
    if (recording && gaps > 0) return { tone: "warn", text: gaps === 1 ? "1 gap" : `${gaps} gaps` };
    return { tone: "ok", text: "OK" };
  }
  if (linkState === "reconnecting") {
    if (!attempt) return { tone: "warn", text: "Retrying" };
    return { tone: "warn", text: maxAttempts ? `Retry ${attempt}/${maxAttempts}` : `Retry ${attempt}` };
  }
  if (recording) return { tone: "bad", text: "Lost" };
  return { tone: "idle", text: "-" };
}

/** Battery for the glance row; tone bad when the device flags it low. */
export function batteryView(status) {
  if (status == null) return { tone: "idle", text: "-" };
  return { tone: isLowBattery(status) ? "bad" : "ok", text: `${status.batteryMv} mV` };
}

/** Confirmation that stays on screen after a marker tap. */
export function lastMarkerText(marker) {
  return marker ? `Last: ${marker.text} at ${formatDuration(marker.atS)}` : "No marker yet";
}

const kB = (bytes) => `${(bytes / 1024).toFixed(0)} kB`;

/**
 * Message once a save was started. "Saved" is what the page knows: the file was handed to the
 * download or to the share sheet. Whether it arrived the page cannot see, hence the last sentence.
 */
export function savedText(name, sizeBytes, durationS) {
  return `Saved ${name} (${kB(sizeBytes)}). Clip length ${formatDuration(durationS)}. Not in Downloads? Tap Save again.`;
}

/**
 * A recording an earlier visit left in the safety copy (journal.js), as the page offers it: the
 * text, the name it is saved under and the label of its save button. `s` is the journal's record
 * {startedMs, size, saved, name}; `startedText` is startedMs in the phone's local time;
 * `justSaved` is true right after its save button started a save.
 */
export function foundView(s, startedText, justSaved = false) {
  const name = s.name ?? pkrawFilename(new Date(s.startedMs)).replace(".pkraw", "-recovered.pkraw");
  const size = kB(s.size);
  if (justSaved) {
    return { tone: "info", name, saveLabel: "Save again", text: `Saved ${name} (${size}). Not in Downloads? Tap Save again.` };
  }
  if (s.saved) {
    return {
      tone: "info", name, saveLabel: "Save again",
      text: `Last saved clip: ${name} (${size}). Kept on this phone until you start the next recording.`,
    };
  }
  return { tone: "warn", name, saveLabel: "Save it", text: `A recording started ${startedText} was not saved (${size}).` };
}
