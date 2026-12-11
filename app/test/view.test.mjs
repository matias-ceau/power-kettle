import test from "node:test";
import assert from "node:assert/strict";
import { statusView, linkView, batteryView, lastMarkerText, savedText, foundView } from "../js/format.js";

const base = { hasBluetooth: true, linkState: "disconnected", recording: false, unsaved: false };

test("statusView: one clear title and tone per page state", () => {
  const v = (o) => statusView({ ...base, ...o });
  assert.deepEqual(v({ hasBluetooth: false }), { tone: "bad", title: "No Web Bluetooth" });
  assert.deepEqual(v({}), { tone: "idle", title: "Not connected" });
  assert.deepEqual(v({ linkState: "connecting" }), { tone: "idle", title: "Connecting..." });
  assert.deepEqual(v({ linkState: "connected" }), { tone: "ok", title: "Ready" });
  assert.deepEqual(v({ linkState: "connected", recording: true }), { tone: "rec", title: "Recording" });
  assert.deepEqual(v({ linkState: "connected", recording: true, stalled: true }), { tone: "bad", title: "No data" });
  // No "of 5": while a recording runs the reconnect attempts never end.
  assert.deepEqual(v({ linkState: "reconnecting", recording: true, attempt: 2 }), { tone: "warn", title: "Link lost, retry 2" });
  assert.deepEqual(v({ linkState: "reconnecting", recording: true, attempt: 37 }), { tone: "warn", title: "Link lost, retry 37" });
  assert.deepEqual(v({ linkState: "reconnecting", recording: true }), { tone: "warn", title: "Link lost, retrying" });
  assert.deepEqual(v({ linkState: "disconnected", recording: true }), { tone: "bad", title: "Link lost" });
  assert.deepEqual(v({ linkState: "connected", unsaved: true }), { tone: "warn", title: "Stopped, not saved" });
  assert.deepEqual(v({ linkState: "reconnecting" }), { tone: "warn", title: "Reconnecting..." });
  // A stopped recording whose save was started is not "unsaved": the page is ready for the next one.
  assert.deepEqual(v({ linkState: "connected", unsaved: false }), { tone: "ok", title: "Ready" });
});

test("linkView: OK, gaps, retry count, lost", () => {
  assert.deepEqual(linkView({ linkState: "connected", recording: false, gaps: 3 }), { tone: "ok", text: "OK" });
  assert.deepEqual(linkView({ linkState: "connected", recording: true, gaps: 0 }), { tone: "ok", text: "OK" });
  assert.deepEqual(linkView({ linkState: "connected", recording: true, gaps: 1 }), { tone: "warn", text: "1 gap" });
  assert.deepEqual(linkView({ linkState: "connected", recording: true, gaps: 4 }), { tone: "warn", text: "4 gaps" });
  // With no recording running it gives up after maxAttempts; while recording it never does.
  assert.deepEqual(linkView({ linkState: "reconnecting", recording: false, attempt: 3, maxAttempts: 5 }), { tone: "warn", text: "Retry 3/5" });
  assert.deepEqual(linkView({ linkState: "reconnecting", recording: true, attempt: 3 }), { tone: "warn", text: "Retry 3" });
  assert.deepEqual(linkView({ linkState: "reconnecting", recording: true }), { tone: "warn", text: "Retrying" });
  assert.deepEqual(linkView({ linkState: "disconnected", recording: true }), { tone: "bad", text: "Lost" });
  assert.deepEqual(linkView({ linkState: "disconnected", recording: false }), { tone: "idle", text: "-" });
});

test("batteryView keeps mV (the build guide compares it with a multimeter) and flags low", () => {
  assert.deepEqual(batteryView(null), { tone: "idle", text: "-" });
  assert.deepEqual(batteryView({ flags: 0b01, batteryMv: 3950 }), { tone: "ok", text: "3950 mV" });
  assert.deepEqual(batteryView({ flags: 0b10, batteryMv: 3460 }), { tone: "bad", text: "3460 mV" });
});

test("lastMarkerText confirms the last marker with its clip time", () => {
  assert.equal(lastMarkerText(null), "No marker yet");
  assert.equal(lastMarkerText({ text: "swing 2H", atS: 95.4 }), "Last: swing 2H at 1:35");
});

test("savedText starts like the documented message, adds the clip length and points at Save again", () => {
  assert.equal(
    savedText("pk-20261210-183320.pkraw", 1048576, 200.2),
    "Saved pk-20261210-183320.pkraw (1024 kB). Clip length 3:20. Not in Downloads? Tap Save again.",
  );
});

// ---- foundView: recordings an earlier visit left in the safety copy ---------------------------

const startedMs = new Date(2026, 11, 10, 18, 30, 5).getTime(); // local time, like the file names

test("foundView: a recording that was never saved is offered under a -recovered name", () => {
  const v = foundView({ startedMs, size: 2048, saved: false, name: null }, "10/12/2026, 18:30:05");
  assert.deepEqual(v, {
    tone: "warn",
    name: "pk-20261210-183005-recovered.pkraw",
    saveLabel: "Save it",
    text: "A recording started 10/12/2026, 18:30:05 was not saved (2 kB).",
  });
});

test("foundView: a recording whose save was started keeps its name and can be saved again", () => {
  const v = foundView({ startedMs, size: 1048576, saved: true, name: "pk-20261210-183320.pkraw" }, "ignored");
  assert.deepEqual(v, {
    tone: "info",
    name: "pk-20261210-183320.pkraw",
    saveLabel: "Save again",
    text: "Last saved clip: pk-20261210-183320.pkraw (1024 kB). Kept on this phone until you start the next recording.",
  });
});

test("foundView: right after its save button started a save", () => {
  const v = foundView({ startedMs, size: 2048, saved: false, name: null }, "ignored", true);
  assert.deepEqual(v, {
    tone: "info",
    name: "pk-20261210-183005-recovered.pkraw",
    saveLabel: "Save again",
    text: "Saved pk-20261210-183005-recovered.pkraw (2 kB). Not in Downloads? Tap Save again.",
  });
});
