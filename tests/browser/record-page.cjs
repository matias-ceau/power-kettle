// The record page in Chromium, against the fake box in fakebt.js (with Android's rule: one GATT
// operation at a time). Serves app/ itself; set PK_BASE to check a deployed copy instead, e.g.
// PK_BASE=https://matias-ceau.github.io/power-kettle
// Usage: node record-page.cjs [scenario-regex]      (needs Playwright with Chromium, and python3)
const { chromium } = require("playwright");
const http = require("node:http");
const path = require("node:path");
const fs = require("node:fs");
const os = require("node:os");
const { execFileSync } = require("node:child_process");

const REPO = process.env.PK_REPO || path.resolve(__dirname, "../..");
const FAKE = path.join(__dirname, "fakebt.js");
const OUT = fs.mkdtempSync(path.join(os.tmpdir(), "pk-record-page-")); // saved files
let BASE = process.env.PK_BASE || null; // null: app/ is served from here, on a free port
const only = process.argv[2] ? new RegExp(process.argv[2]) : null;

let failures = 0;
function check(cond, what, detail = "") {
  if (cond) console.log(`  ok   ${what}`);
  else { failures++; console.log(`  FAIL ${what} ${detail}`); }
}
const eq = (a, b, what) => check(JSON.stringify(a) === JSON.stringify(b), what, `got ${JSON.stringify(a)}, want ${JSON.stringify(b)}`);
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function open(browser, { opts = {}, fakeClock = false, context = null } = {}) {
  const ctx = context ?? await browser.newContext({ acceptDownloads: true, viewport: { width: 412, height: 915 } });
  const page = await ctx.newPage();
  const logs = [];
  page.on("console", (m) => logs.push(`${m.type()}: ${m.text()}`));
  page.on("pageerror", (e) => logs.push(`pageerror: ${e.message}`));
  if (fakeClock) await page.clock.install({ time: new Date("2026-12-11T09:00:00") });
  await page.addInitScript({ content: `window.__pkOpts = ${JSON.stringify({ androidBusy: true, ...opts })};
    try { Object.defineProperty(navigator, "wakeLock", { configurable: true, value: {
      request: async () => { const s = new EventTarget(); s.release = async () => {}; return s; } } }); } catch {}` });
  await page.addInitScript({ path: FAKE });
  await page.goto(`${BASE}/record.html`);
  return { ctx, page, logs };
}

async function ui(page) {
  return page.evaluate(() => {
    const t = (id) => document.getElementById(id)?.textContent ?? null;
    const shown = (id) => { const n = document.getElementById(id); return !!n && !n.hidden && n.offsetParent !== null; };
    const btn = (id) => { const n = document.getElementById(id); return shown(id) ? (n.disabled ? `[${n.textContent}]` : n.textContent) : null; };
    return {
      tone: document.getElementById("status").dataset.tone, title: t("conn-state"), clock: t("r-duration"),
      battery: t("r-battery"), link: t("r-link"), message: t("message"),
      messageTone: document.getElementById("message").className,
      connect: btn("connect"), start: btn("start"), stop: btn("stop"), stopClass: document.getElementById("stop").className,
      markers: shown("markers-card"), lastMarker: t("last-marker"),
      samples: Number(t("r-samples")), rate: t("r-rate"), gaps: t("r-gaps"), runs: t("r-runs"),
      banners: ["bt-missing", "low-battery", "mtu-small", "not-streaming"].filter(shown),
      found: [...document.querySelectorAll(".found")].map((b) => ({
        cls: b.className, text: b.querySelector("p").textContent, buttons: [...b.querySelectorAll("button")].map((x) => x.textContent),
      })),
      overlaps: window.__pk ? window.__pk.stats.overlaps : null,
    };
  });
}

async function download(page, action, name) {
  const [dl] = await Promise.all([page.waitForEvent("download", { timeout: 10000 }), action()]);
  const file = path.join(OUT, name);
  await dl.saveAs(file);
  return { file, suggested: dl.suggestedFilename(), bytes: fs.readFileSync(file) };
}

function pyInfo(file) {
  try {
    return execFileSync("python3", ["-m", "powerkettle", "info", file], {
      env: { ...process.env, PYTHONPATH: REPO, PYTHONDONTWRITEBYTECODE: "1" }, encoding: "utf8",
    });
  } catch (e) { return `EXIT ${e.status}: ${e.stdout}${e.stderr}`; }
}
function pyEvents(file) {
  const code = `
import json, sys
from powerkettle.rawlog import read_rawlog
log = read_rawlog(sys.argv[1])
print(json.dumps({"events": [e.get("e") for e in getattr(log, "events", [])] if hasattr(log, "events") else None,
                  "attrs": [a for a in dir(log) if not a.startswith("_")]}))`;
  try {
    return execFileSync("python3", ["-c", code, file], { env: { ...process.env, PYTHONPATH: REPO, PYTHONDONTWRITEBYTECODE: "1" }, encoding: "utf8" });
  } catch (e) { return `EXIT ${e.status}: ${e.stdout}${e.stderr}`; }
}

const scenarios = {
  // ---------------------------------------------------------------------------------------------
  async "A happy path, save again, safety copy across reloads"(browser) {
    const { ctx, page, logs } = await open(browser);
    let u = await ui(page);
    eq([u.tone, u.title, u.connect, u.start, u.stop, u.markers, u.clock], ["idle", "Not connected", "Connect", null, null, false, "0:00"], "first load: only Connect");
    eq(u.found, [], "first load: nothing found in the safety copy");

    await page.click("#connect");
    await page.waitForFunction(() => document.getElementById("conn-state").textContent === "Ready");
    await sleep(1200); // first status notification
    u = await ui(page);
    eq([u.tone, u.connect, u.start, u.stop, u.markers], ["ok", null, "Start recording", null, false], "connected: only Start");
    check(/^\d{4} mV$/.test(u.battery), "battery shown in mV", u.battery);
    eq(u.link, "OK", "link OK");
    eq(u.overlaps, 0, "Android rule: no overlapping GATT operation during connect");

    await page.click("#start");
    await sleep(2600);
    u = await ui(page);
    eq([u.tone, u.title, u.connect, u.start, u.stop, u.stopClass, u.markers], ["rec", "Recording", null, null, "Stop & save", "danger", true], "recording: markers and Stop & save");
    check(u.samples > 700 && u.samples < 1300, "samples climbing", String(u.samples));
    check(Math.abs(Number(u.rate) - 400) < 40, "live rate about 400 Hz", u.rate);
    eq(u.clock, "0:02", "clock runs");
    await page.locator("#markers button", { hasText: "snatch L" }).click();
    u = await ui(page);
    check(/^Last: snatch L at 0:0\d$/.test(u.lastMarker), "marker confirmed", u.lastMarker);
    await sleep(500);

    const first = await download(page, () => page.click("#stop"), "A1.pkraw");
    await sleep(300);
    u = await ui(page);
    eq([u.tone, u.title, u.clock, u.start, u.stop, u.stopClass, u.markers], ["ok", "Ready", "0:00", "Start recording", "Save again", "", false], "after save: Ready, Start and Save again");
    check(new RegExp(`^Saved ${first.suggested.replace(".", "\\.")} \\(\\d+ kB\\)\\. Clip length 0:0\\d\\. Not in Downloads\\? Tap Save again\\.$`).test(u.message), "saved message", u.message);
    eq(u.messageTone, "ok", "saved message is green");
    check(/^pk-\d{8}-\d{6}\.pkraw$/.test(first.suggested), "file name", first.suggested);
    eq(u.overlaps, 0, "no overlapping GATT operation in the whole clip");

    const again = await download(page, () => page.click("#stop"), "A2.pkraw");
    eq(again.suggested, first.suggested, "Save again: same file name");
    check(again.bytes.equals(first.bytes), "Save again: same bytes");
    const info = pyInfo(first.file);
    console.log(info.split("\n").map((l) => "       | " + l).join("\n"));
    check(!info.startsWith("EXIT"), "python reads the saved file");

    // Reload: the saved clip is still offered from the safety copy, byte for byte.
    await page.reload();
    await page.waitForSelector(".found");
    u = await ui(page);
    eq(u.found.length, 1, "after reload: one found recording");
    eq(u.found[0].cls, "card found", "it is shown as a plain card (it was saved)");
    check(u.found[0].text.startsWith(`Last saved clip: ${first.suggested} (`), "found text names the file", u.found[0].text);
    eq(u.found[0].buttons, ["Save again", "Discard"], "found buttons");
    const fromCopy = await download(page, () => page.locator(".found button", { hasText: "Save again" }).click(), "A3.pkraw");
    eq(fromCopy.suggested, first.suggested, "safety copy: same file name");
    check(fromCopy.bytes.equals(first.bytes), "safety copy equals the file saved from memory, byte for byte", `${fromCopy.bytes.length} vs ${first.bytes.length}`);

    // The next Start lets the saved clip go.
    await page.click("#connect");
    await page.waitForFunction(() => document.getElementById("conn-state").textContent === "Ready");
    await page.click("#start");
    await sleep(2300);
    u = await ui(page);
    eq(u.found, [], "Start removes the offer of the saved clip");
    const beforeCrash = u.samples;

    // Reload in the middle of a recording (the browser asks; accept), as a crash would.
    page.once("dialog", (d) => d.accept());
    await page.reload();
    await page.waitForSelector(".found");
    u = await ui(page);
    eq(u.found.length, 1, "after a reload mid-recording: one found recording");
    eq(u.found[0].cls, "banner found", "it is shown as a warning (never saved)");
    check(/^A recording started .* was not saved \(\d+ kB\)\.$/.test(u.found[0].text), "found text", u.found[0].text);
    eq(u.found[0].buttons, ["Save it", "Discard"], "found buttons");
    const rec = await download(page, () => page.locator(".found button", { hasText: "Save it" }).click(), "A4-recovered.pkraw");
    check(/^pk-\d{8}-\d{6}-recovered\.pkraw$/.test(rec.suggested), "recovered file name", rec.suggested);
    const info2 = pyInfo(rec.file);
    console.log(info2.split("\n").map((l) => "       | " + l).join("\n"));
    check(!info2.startsWith("EXIT"), "python reads the recovered file");
    const m = info2.match(/samples[^\d]*(\d+)/i);
    check(m && Number(m[1]) >= beforeCrash - 800 && Number(m[1]) > 300, "recovered file holds the recording up to about a second before the reload", `${m && m[1]} vs ${beforeCrash} on screen`);
    await sleep(200);
    u = await ui(page);
    check(u.found[0].text.startsWith(`Saved ${rec.suggested} (`), "box confirms the save", u.found[0].text);
    eq(u.found[0].buttons, ["Save again", "Discard"], "box now offers Save again");

    // Discard asks first, then the copy is gone for good.
    await page.reload();
    await page.waitForSelector(".found");
    u = await ui(page);
    check(u.found[0].text.startsWith(`Last saved clip: ${rec.suggested} (`), "next load: offered as the last saved clip", u.found[0].text);
    let question = null;
    page.once("dialog", (d) => { question = d.message(); d.accept(); });
    await page.locator(".found button", { hasText: "Discard" }).click();
    await sleep(300);
    eq(question, `Remove the browser's copy of ${rec.suggested}? The file you saved stays.`, "discard question");
    eq((await ui(page)).found, [], "discarded");
    await page.reload();
    await sleep(500);
    eq((await ui(page)).found, [], "still gone after a reload");
    const bad = logs.filter((l) => /pageerror|error:/.test(l));
    eq(bad, [], "no page errors");
    await ctx.close();
  },

  // ---------------------------------------------------------------------------------------------
  async "B link lost while recording: retries without end, resumes"(browser) {
    const { ctx, page, logs } = await open(browser, { fakeClock: true });
    const run = (ms) => page.clock.runFor(ms);
    await page.click("#connect");
    await run(1500);
    await page.click("#start");
    await run(5000);
    let u = await ui(page);
    eq([u.title, u.runs], ["Recording", "1"], "recording");
    await page.evaluate(() => window.__pk.powerOff());
    await run(100);
    u = await ui(page);
    eq([u.tone, u.title, u.link, u.message, u.messageTone], ["warn", "Link lost, retry 1", "Retry 1", "Bring the phone closer, or check that the box is still on.", "error"], "link lost: what the panel says");
    eq([u.connect, u.start, u.stop, u.markers], [null, null, "Stop & save", true], "link lost: Stop & save stays, no Connect needed");
    await run(90_000); // 1+2+4+8+16 = 31 s for five attempts, then one every 16 s
    u = await ui(page);
    check(/^Link lost, retry (8|9)$/.test(u.title), "still retrying after 90 s (it used to give up after 31 s)", u.title);
    eq(u.stop, "Stop & save", "still recording");
    const clockDuring = u.clock;
    await page.evaluate(() => window.__pk.powerOn());
    await run(20_000);
    u = await ui(page);
    eq([u.tone, u.title, u.runs, u.message, u.messageTone], ["rec", "Recording", "2", "Reconnected. Recording goes on; the seconds without a link are missing.", ""], "reconnected: recording resumed as run 2");
    check(Math.abs(Number(u.rate) - 400) < 40, "live rate is that of the new run (about 400 Hz)", u.rate);
    check(u.clock > clockDuring, "clock kept running", `${clockDuring} -> ${u.clock}`);
    eq(u.overlaps, 0, "no overlapping GATT operation");
    const f = await download(page, () => page.click("#stop"), "B.pkraw");
    await run(500);
    const info = pyInfo(f.file);
    console.log(info.split("\n").map((l) => "       | " + l).join("\n"));
    check(!info.startsWith("EXIT"), "python reads the file");
    console.log("       | " + pyEvents(f.file).trim());
    eq(logs.filter((l) => /pageerror/.test(l)), [], "no page errors");
    await ctx.close();
  },

  // ---------------------------------------------------------------------------------------------
  async "C stop while the link is down: saved, and the result stays on screen"(browser) {
    const { ctx, page, logs } = await open(browser, { fakeClock: true });
    const run = (ms) => page.clock.runFor(ms);
    await page.click("#connect");
    await run(1500);
    await page.click("#start");
    await run(4000);
    await page.evaluate(() => window.__pk.powerOff());
    await run(2500);
    const f = await download(page, () => page.click("#stop"), "C.pkraw");
    await run(300);
    let u = await ui(page);
    check(u.message.startsWith(`Saved ${f.suggested} (`), "saved while the link is down", u.message);
    eq([u.title, u.stop, u.start], ["Reconnecting...", "Save again", null], "panel: reconnecting, Save again");
    await run(60_000); // the retry loop ends: no recording is running any more
    u = await ui(page);
    eq([u.tone, u.title, u.connect, u.stop], ["idle", "Not connected", "Connect", "Save again"], "gave up after Stop: Connect again");
    check(u.message.startsWith(`Saved ${f.suggested} (`), "the save result is still on screen", u.message);
    const info = pyInfo(f.file);
    check(!info.startsWith("EXIT"), "python reads the file");
    eq(logs.filter((l) => /pageerror/.test(l)), [], "no page errors");
    await ctx.close();
  },

  // ---------------------------------------------------------------------------------------------
  async "D small MTU: status reads share the link with commands, no overlap"(browser) {
    const { ctx, page, logs } = await open(browser, { opts: { mtu: 23 }, fakeClock: true });
    const run = (ms) => page.clock.runFor(ms);
    await page.click("#connect");
    await run(3000);
    let u = await ui(page);
    eq(u.banners, ["mtu-small"], "MTU banner shown");
    check(/^\d{4} mV$/.test(u.battery), "battery still shown (read instead of notified)", u.battery);
    await page.click("#start");
    await run(6000);
    u = await ui(page);
    eq(u.title, "Recording", "recording at MTU 23");
    check(u.samples > 1500, "samples arrive", String(u.samples));
    const f = await download(page, () => page.click("#stop"), "D.pkraw");
    await run(2000);
    u = await ui(page);
    eq(u.overlaps, 0, "Android rule: reads, writes and subscribes never overlapped");
    check(!pyInfo(f.file).startsWith("EXIT"), "python reads the file");
    eq(logs.filter((l) => /pageerror/.test(l)), [], "no page errors");
    await ctx.close();
  },

  // ---------------------------------------------------------------------------------------------
  async "E connect failures: a closed chooser is silent, real errors are shown"(browser) {
    for (const [chooser, want] of [["cancel", ""], ["noadapter", "Connect failed: Bluetooth adapter not available."]]) {
      const { ctx, page } = await open(browser, { opts: { chooser } });
      await page.click("#connect");
      await sleep(400);
      const u = await ui(page);
      eq([u.title, u.connect, u.message], ["Not connected", "Connect", want], `chooser ${chooser}`);
      await ctx.close();
    }
    const { ctx, page } = await open(browser, { opts: { hasService: false } });
    await page.click("#connect");
    await sleep(800);
    const u = await ui(page);
    check(u.message.startsWith("Connect failed: No Services matching UUID"), "wrong device is reported", u.message);
    eq([u.title, u.connect], ["Not connected", "Connect"], "back to Connect");
    await ctx.close();
  },

  // ---------------------------------------------------------------------------------------------
  async "F a slow stop: the button stays off while the save is at work"(browser) {
    const { ctx, page } = await open(browser, { opts: { opDelayMs: 1500 }, fakeClock: true });
    const run = (ms) => page.clock.runFor(ms);
    await page.click("#connect");
    await run(6000);
    await page.click("#start");
    await run(5000);
    const dl = page.waitForEvent("download", { timeout: 10000 });
    await page.click("#stop");
    await run(1200); // a status notification arrives while the stop write is still under way
    let u = await ui(page);
    eq([u.title, u.stop, u.start], ["Stopped, not saved", "[Save file]", null], "while stopping: button shown but off");
    await run(1500);
    await dl;
    await run(300);
    u = await ui(page);
    eq([u.title, u.stop], ["Ready", "Save again"], "saved once the stop was written");
    await ctx.close();
  },

  // ---------------------------------------------------------------------------------------------
  async "H no data while connected: the panel says so, and Recording means samples arrive"(browser) {
    const { ctx, page, logs } = await open(browser, { fakeClock: true });
    const run = (ms) => page.clock.runFor(ms);
    await page.click("#connect");
    await run(1500);
    await page.click("#start");
    await run(10_000);
    let u = await ui(page);
    eq([u.tone, u.title, u.banners, u.markers], ["rec", "Recording", [], true], "10 s of recording with samples: no banner");
    // The sensor stops giving samples; the box stays connected and its status keeps saying streaming.
    await page.evaluate(() => { window.__pk.fw.sensorDead = true; });
    await run(2500);
    u = await ui(page);
    eq([u.tone, u.title, u.banners], ["rec", "Recording", []], "2.5 s without samples: nothing shown yet (the box restarts its sensor in about 2 s)");
    await run(1000);
    u = await ui(page);
    eq([u.tone, u.title, u.banners, u.markers, u.stop], ["bad", "No data", ["not-streaming"], false, "Stop & save"], "3.5 s without samples: red No data, banner, Stop & save stays");
    const banner = await page.locator("#not-streaming").textContent();
    console.log("       | banner: " + banner);
    check(/^No data from the box\./.test(banner), "banner names the symptom", banner);
    await page.evaluate(() => { window.__pk.fw.sensorDead = false; });
    await run(500);
    u = await ui(page);
    eq([u.tone, u.title, u.banners, u.markers], ["rec", "Recording", [], true], "samples are back: Recording again, markers back");

    // Link lost for longer than 3 s and back: right after the reconnect the panel must not flash No data.
    await page.evaluate(() => {
      window.__titles = [];
      new MutationObserver((recs) => { for (const r of recs) for (const n of r.addedNodes) window.__titles.push(n.data); })
        .observe(document.getElementById("conn-state"), { childList: true });
    });
    await page.evaluate(() => window.__pk.powerOff());
    await run(9000);
    await page.evaluate(() => window.__pk.powerOn());
    await run(20_000);
    u = await ui(page);
    const titles = await page.evaluate(() => window.__titles);
    console.log("       | titles since the link loss: " + JSON.stringify(titles));
    eq([u.tone, u.title, u.runs], ["rec", "Recording", "2"], "reconnected: recording resumed as run 2");
    check(titles.length > 0 && !titles.includes("No data"), "no No data flash between link loss and the resumed recording", JSON.stringify(titles));
    const f = await download(page, () => page.click("#stop"), "H.pkraw");
    await run(500);
    const info = pyInfo(f.file);
    console.log(info.split("\n").map((l) => "       | " + l).join("\n"));
    check(!info.startsWith("EXIT"), "python reads the file recorded across the sensor outage");
    eq(logs.filter((l) => /pageerror/.test(l)), [], "no page errors");
    await ctx.close();

    // A box that ignores start (no samples at all after Start).
    const second = await open(browser, { fakeClock: true });
    const run2 = (ms) => second.page.clock.runFor(ms);
    await second.page.click("#connect");
    await run2(1500);
    await second.page.evaluate(() => { window.__pk.fw.imuOk = false; });
    await second.page.click("#start");
    await run2(2900);
    u = await ui(second.page);
    eq([u.tone, u.title, u.banners], ["rec", "Recording", []], "start ignored, 2.9 s: not flagged yet");
    await run2(600);
    u = await ui(second.page);
    eq([u.tone, u.title, u.banners, u.stop], ["bad", "No data", ["not-streaming"], "Stop & save"], "start ignored, 3.5 s: red No data");
    await download(second.page, () => second.page.click("#stop"), "H2.pkraw");
    await run2(500);
    u = await ui(second.page);
    eq([u.tone, u.title, u.banners], ["ok", "Ready", []], "after Stop & save the panel is back to Ready");
    eq(second.logs.filter((l) => /pageerror/.test(l)), [], "no page errors");
    await second.ctx.close();
  },

  // ---------------------------------------------------------------------------------------------
  async "G no Web Bluetooth"(browser) {
    const ctx = await browser.newContext({ viewport: { width: 412, height: 915 } });
    const page = await ctx.newPage();
    await page.addInitScript({ content: `try { Object.defineProperty(navigator, "bluetooth", { configurable: true, value: undefined }); } catch {}` });
    await page.goto(`${BASE}/record.html`);
    await sleep(300);
    const u = await ui(page);
    eq([u.tone, u.title, u.connect, u.start, u.stop, u.banners], ["bad", "No Web Bluetooth", null, null, null, ["bt-missing"]], "explains itself, offers no button");
    await ctx.close();
  },
};

const TYPES = { ".html": "text/html; charset=utf-8", ".js": "application/javascript; charset=utf-8", ".css": "text/css; charset=utf-8", ".json": "application/json; charset=utf-8" };

/** Serves app/ under /app/ on a free port; resolves with the server. */
function serveApp() {
  const root = path.join(REPO, "app");
  const server = http.createServer((req, res) => {
    const rel = decodeURIComponent(new URL(req.url, "http://x").pathname).replace(/^\/app\//, "");
    const file = path.join(root, rel.endsWith("/") || rel === "" ? `${rel}index.html` : rel);
    if (!req.url.startsWith("/app/") || !file.startsWith(root) || !fs.existsSync(file) || fs.statSync(file).isDirectory()) { res.writeHead(404).end("not found"); return; }
    res.writeHead(200, { "Content-Type": TYPES[path.extname(file)] || "application/octet-stream", "Cache-Control": "no-store" }).end(fs.readFileSync(file));
  });
  return new Promise((resolve) => server.listen(0, "127.0.0.1", () => resolve(server)));
}

(async () => {
  const server = BASE ? null : await serveApp();
  BASE ||= `http://127.0.0.1:${server.address().port}/app`;
  const browser = await chromium.launch(process.env.PK_PROXY ? { proxy: { server: process.env.PK_PROXY } } : {});
  for (const [name, fn] of Object.entries(scenarios)) {
    if (only && !only.test(name)) continue;
    console.log(`\n== ${name}`);
    try { await fn(browser); } catch (e) { failures++; console.log(`  FAIL scenario threw: ${e.stack}`); }
  }
  await browser.close();
  server?.closeAllConnections();
  server?.close();
  fs.rmSync(OUT, { recursive: true, force: true });
  console.log(`\n${failures === 0 ? "ALL PASSED" : failures + " FAILURE(S)"}`);
  process.exit(failures ? 1 : 0);
})();
