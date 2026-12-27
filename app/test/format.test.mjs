import test from "node:test";
import assert from "node:assert/strict";
import {
  pkrawFilename, formatDuration, measuredRateHz, buildMeta, isLowBattery, MARKERS,
  isTruncatedStatus, StreamingWatch, controls, isChooserCancel,
} from "../js/format.js";

test("pkrawFilename uses local time, zero padded", () => {
  assert.equal(pkrawFilename(new Date(2026, 0, 5, 7, 8, 9)), "pk-20260105-070809.pkraw");
  assert.equal(pkrawFilename(new Date(2026, 11, 31, 23, 59, 59)), "pk-20261231-235959.pkraw");
});

test("formatDuration is m:ss, h:mm:ss from an hour", () => {
  assert.equal(formatDuration(0), "0:00");
  assert.equal(formatDuration(59.9), "0:59");
  assert.equal(formatDuration(65), "1:05");
  assert.equal(formatDuration(3600), "1:00:00");
  assert.equal(formatDuration(3725), "1:02:05");
  assert.equal(formatDuration(-3), "0:00");
});

test("measuredRateHz is samples per second, 0 when no time elapsed", () => {
  assert.equal(measuredRateHz(4000, 10), 400);
  assert.equal(measuredRateHz(5, 0), 0);
  assert.equal(measuredRateHz(0, 0), 0);
});

test("buildMeta matches the recorder meta contract", () => {
  const m = buildMeta("UA/1", new Date(Date.UTC(2026, 9, 14, 12, 0, 0)));
  assert.deepEqual(m, { app: "powerkettle-record", v: 1, ua: "UA/1", created: "2026-10-14T12:00:00.000Z" });
});

test("isLowBattery reads status flag bit1", () => {
  assert.equal(isLowBattery({ flags: 0b01 }), false);
  assert.equal(isLowBattery({ flags: 0b10 }), true);
  assert.equal(isLowBattery(null), false);
});

test("MARKERS lists the brief's exercise markers", () => {
  assert.deepEqual(MARKERS, ["snatch L", "snatch R", "swing 2H", "swing L", "swing R", "rest", "overhead hold", "table lift"]);
});

test("isTruncatedStatus: any status shorter than 28 bytes was cut by a small MTU", () => {
  assert.equal(isTruncatedStatus(new Uint8Array(20)), true); // MTU 23, the default
  assert.equal(isTruncatedStatus(new Uint8Array(24)), true); // MTU 27
  for (let n = 0; n < 28; n++) assert.equal(isTruncatedStatus(new Uint8Array(n)), true, String(n));
  assert.equal(isTruncatedStatus(new Uint8Array(28)), false);
  assert.equal(isTruncatedStatus(new Uint8Array(29)), false); // not cut: reported as a bad packet
});

test("StreamingWatch: a start that no packet follows within 3 s is a stall", () => {
  const w = new StreamingWatch();
  assert.equal(w.stalled(10_000), false); // nothing is watched before a start
  w.started(1000);
  assert.equal(w.stalled(4000), false);   // exactly 3 s: not yet
  assert.equal(w.stalled(4001), true);    // the box ignored the start, or its sensor gives nothing
});

test("StreamingWatch: packets keep it quiet; a hole of more than 3 s is a stall until the next packet", () => {
  const w = new StreamingWatch();
  w.started(1000);
  w.data(1050);
  w.data(60_000);
  assert.equal(w.stalled(63_000), false); // 3 s after the last packet: not yet
  assert.equal(w.stalled(63_001), true);  // the sensor stopped answering, or the link is dying
  w.data(64_000);                         // samples are back
  assert.equal(w.stalled(64_100), false);
});

test("StreamingWatch: a new start gives the box 3 s again, and stop ends the watch", () => {
  const w = new StreamingWatch();
  w.started(1000);
  w.data(1050);
  w.started(30_000);                      // start sent again after a reconnect
  assert.equal(w.stalled(30_100), false); // the packets from before the reconnect do not count against it
  assert.equal(w.stalled(33_000), false);
  assert.equal(w.stalled(33_001), true);
  w.stop();
  assert.equal(w.stalled(99_000), false);
});

// ---- controls: which buttons are usable, and what they say ------------------------------------

const idle = { hasBluetooth: true, linkState: "connected", hasRecording: false, recording: false, saveStarted: false };

test("controls: Connect is usable only when Bluetooth exists and the link is down", () => {
  assert.equal(controls({ ...idle, linkState: "disconnected" }).connect, true);
  assert.equal(controls({ ...idle, linkState: "disconnected", hasBluetooth: false }).connect, false);
  for (const linkState of ["connecting", "connected", "reconnecting"]) {
    assert.equal(controls({ ...idle, linkState }).connect, false, linkState);
  }
});

test("controls: Connect stays on screen (disabled) while connecting, and is gone once connected", () => {
  const connecting = controls({ ...idle, linkState: "connecting" });
  assert.equal(connecting.connectShown, true);
  assert.equal(connecting.connect, false);
  assert.equal(connecting.connectLabel, "Connecting...");
  assert.equal(controls({ ...idle, linkState: "disconnected" }).connectLabel, "Connect");
  assert.equal(controls({ ...idle, linkState: "disconnected" }).connectShown, true);
  for (const linkState of ["connected", "reconnecting"]) {
    assert.equal(controls({ ...idle, linkState }).connectShown, false, linkState);
  }
  assert.equal(controls({ ...idle, linkState: "disconnected", hasBluetooth: false }).connectShown, false);
  // With a recording running and the link down for good, the same button resumes it.
  assert.equal(controls({ ...idle, linkState: "disconnected", hasRecording: true, recording: true }).connectLabel, "Reconnect");
});

test("controls: connected with no recording: Start only", () => {
  const c = controls(idle);
  assert.equal(c.start, true);
  assert.equal(c.stop, false);
  assert.equal(c.stopShown, false);
  assert.equal(c.mark, false);
  assert.equal(controls({ ...idle, linkState: "disconnected" }).start, false);
});

test("controls: while recording: Stop & save and markers, also while the link is down", () => {
  for (const linkState of ["connected", "reconnecting", "disconnected"]) {
    const c = controls({ ...idle, linkState, hasRecording: true, recording: true });
    assert.equal(c.start, false, linkState);
    assert.equal(c.stop, true, linkState);
    assert.equal(c.stopShown, true, linkState);
    assert.equal(c.stopLabel, "Stop & save");
    assert.equal(c.mark, true, linkState);
  }
});

test("controls: stopped but no save started yet: saving comes before a new recording", () => {
  const c = controls({ ...idle, hasRecording: true });
  assert.equal(c.start, false);
  assert.equal(c.stop, true);
  assert.equal(c.stopLabel, "Save file");
  assert.equal(c.mark, false);
});

test("controls: after a save was started the recording is kept and can be saved again", () => {
  const c = controls({ ...idle, hasRecording: true, saveStarted: true });
  assert.equal(c.start, true);
  assert.equal(c.stop, true);
  assert.equal(c.stopLabel, "Save again");
  assert.equal(c.mark, false);
  // Saving again must not need the device.
  const down = controls({ ...idle, linkState: "disconnected", hasRecording: true, saveStarted: true });
  assert.equal(down.stop, true);
  assert.equal(down.stopLabel, "Save again");
  assert.equal(down.start, false);
});

test("controls: while a save is at work neither a second save nor a new recording can begin", () => {
  // Stop & save was tapped: the stop is being written, or the share sheet is open.
  const stopping = controls({ ...idle, hasRecording: true, saving: true });
  assert.equal(stopping.stop, false);
  assert.equal(stopping.stopShown, true); // stays on screen, disabled
  assert.equal(stopping.start, false);
  // Save again was tapped: Start would otherwise let the recording go while it is being saved.
  const again = controls({ ...idle, hasRecording: true, saveStarted: true, saving: true });
  assert.equal(again.stop, false);
  assert.equal(again.start, false);
});

test("controls: while a start is being written nothing can be saved, stopped or started", () => {
  // Start was tapped with an older, saved recording still in the page. "Save again" now would save
  // neither: the new one has no data yet, and the old one is let go when the start succeeds.
  const c = controls({ ...idle, hasRecording: true, recording: true, starting: true });
  assert.equal(c.stop, false);
  assert.equal(c.stopShown, true);
  assert.equal(c.start, false);
});

// ---- isChooserCancel: which Connect failures may stay silent ----------------------------------

test("isChooserCancel: only closing the chooser is silent; other NotFoundErrors are shown", () => {
  const err = (name, message) => Object.assign(new Error(message), { name });
  // Chrome's texts for the three NotFoundErrors a Connect can end in.
  assert.equal(isChooserCancel(err("NotFoundError", "User cancelled the requestDevice() chooser.")), true);
  assert.equal(isChooserCancel(err("NotFoundError",
    "No Services matching UUID f3a10001-6c1e-4b8e-9d2a-5e7c0b4a1d00 found in Device.")), false);
  assert.equal(isChooserCancel(err("NotFoundError", "Bluetooth adapter not available.")), false);
  assert.equal(isChooserCancel(err("NetworkError", "Connection attempt failed.")), false);
  assert.equal(isChooserCancel(err("SecurityError", "requestDevice() cancelled: needs a user gesture.")), false);
  assert.equal(isChooserCancel(new Error("not connected")), false);
  assert.equal(isChooserCancel(null), false);
});
