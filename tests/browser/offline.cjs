// The site without a connection, in Chromium: what app/sw.js does on a real browser. The site is a
// copy of app/ behind a local server that answers like GitHub Pages (path /power-kettle/,
// Cache-Control: max-age=600, ETag, gzip) and can go down, answer late, lose a file, and "deploy" a
// changed file. The box is the fake one in fakebt.js.
// Usage: node offline.cjs [scenario-regex]      (needs Playwright with Chromium, and python3)
const { chromium } = require("playwright");
const http = require("node:http");
const crypto = require("node:crypto");
const zlib = require("node:zlib");
const path = require("node:path");
const fs = require("node:fs");
const os = require("node:os");
const { execFileSync } = require("node:child_process");

const REPO = process.env.PK_REPO || path.resolve(__dirname, "../..");
const FAKE = path.join(__dirname, "fakebt.js");
const TMP = fs.mkdtempSync(path.join(os.tmpdir(), "pk-offline-")); // site copies, browser profiles, saved files
const OUT = path.join(TMP, "saved");
let PORT = Number(process.env.PK_PORT || 0); // 0: a free one, chosen at the start
let BASE;
const only = process.argv[2] ? new RegExp(process.argv[2]) : null;

let failures = 0;
function check(cond, what, detail = "") {
  if (cond) console.log(`  ok   ${what}`);
  else { failures++; console.log(`  FAIL ${what} ${detail}`); }
}
const eq = (a, b, what) => check(JSON.stringify(a) === JSON.stringify(b), what, `got ${JSON.stringify(a)}, want ${JSON.stringify(b)}`);
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// ---------------------------------------------------------------------------------------------
// The server
const TYPES = { ".html": "text/html; charset=utf-8", ".js": "application/javascript; charset=utf-8", ".mjs": "application/javascript; charset=utf-8",
  ".css": "text/css; charset=utf-8", ".json": "application/json; charset=utf-8", ".bin": "application/octet-stream" };

function makeSite() {
  const root = fs.mkdtempSync(path.join(TMP, "site-"));
  const dir = path.join(root, "power-kettle");
  fs.cpSync(path.join(REPO, "app"), dir, { recursive: true });
  const site = {
    dir, mode: "up", delayMs: 0, missing: new Set(), log: [], gzipped: 0, ageS: 0,
    /** Changes a deployed file. */
    edit(file, from, to) {
      const p = path.join(dir, file);
      const before = fs.readFileSync(p, "utf8");
      if (!before.includes(from)) throw new Error(`${file} has no ${JSON.stringify(from)}`);
      fs.writeFileSync(p, before.replace(from, to));
    },
    /** Requests seen since the last call. */
    seen() { const l = site.log; site.log = []; return l; },
  };
  site.server = http.createServer(async (req, res) => {
    const url = new URL(req.url, BASE);
    site.log.push({ path: url.pathname.replace("/power-kettle/", ""), conditional: !!req.headers["if-none-match"], dest: req.headers["sec-fetch-dest"] || "" });
    if (site.mode === "down") { req.socket.destroy(); return; }
    if (site.delayMs) await sleep(site.delayMs);
    if (res.destroyed || req.socket.destroyed) return;
    let rel = decodeURIComponent(url.pathname).replace(/^\/power-kettle\//, "");
    if (!url.pathname.startsWith("/power-kettle/")) { res.writeHead(404).end("no such site"); return; }
    if (rel === "" || rel.endsWith("/")) rel += "index.html";
    const file = path.join(dir, rel);
    if (site.missing.has(rel) || !file.startsWith(dir) || !fs.existsSync(file) || fs.statSync(file).isDirectory()) {
      res.writeHead(404, { "Content-Type": "text/html; charset=utf-8" }).end("<h1>404</h1>");
      return;
    }
    const raw = fs.readFileSync(file);
    const gzip = /\bgzip\b/.test(req.headers["accept-encoding"] || "");
    const body = gzip ? zlib.gzipSync(raw) : raw;
    const etag = `${gzip ? "W/" : ""}"${crypto.createHash("sha1").update(raw).digest("hex")}"`;
    const headers = { "Content-Type": TYPES[path.extname(file)] || "application/octet-stream", "Cache-Control": "max-age=600", ETag: etag, Vary: "Accept-Encoding" };
    if (req.headers["if-none-match"] === etag) { res.writeHead(304, headers).end(); return; }
    if (site.ageS) headers.Age = String(site.ageS); // as if the answer had been given that long ago
    if (gzip) { headers["Content-Encoding"] = "gzip"; site.gzipped++; }
    headers["Content-Length"] = body.length;
    res.writeHead(200, headers).end(body);
  });
  return site;
}

// ---------------------------------------------------------------------------------------------
// The page
async function newPage(ctx) {
  const page = await ctx.newPage();
  const logs = [];
  page.on("console", (m) => logs.push(`${m.type()}: ${m.text()}`));
  page.on("pageerror", (e) => logs.push(`pageerror: ${e.message}`));
  await page.addInitScript({ content: `window.__pkOpts = ${JSON.stringify({ androidBusy: true })};
    try { Object.defineProperty(navigator, "wakeLock", { configurable: true, value: {
      request: async () => { const s = new EventTarget(); s.release = async () => {}; return s; } } }); } catch {}` });
  await page.addInitScript({ path: FAKE });
  return { page, logs };
}

const view = (page) => page.evaluate(() => {
  const t = (sel) => document.querySelector(sel)?.textContent ?? null;
  const shown = (id) => { const n = document.getElementById(id); return !!n && !n.hidden && n.offsetParent !== null; };
  return {
    title: document.title, h1: t("h1"), state: t("#conn-state"), connect: shown("connect"),
    samples: Number(t("#r-samples")),
    found: [...document.querySelectorAll(".found")].map((b) => b.querySelector("p").textContent),
  };
});

/** Waits until the worker is active and has stored its files. False if that does not happen. */
const workerReady = (page, ms = 8000) => page.evaluate((ms) => Promise.race([
  navigator.serviceWorker ? navigator.serviceWorker.ready.then(() => true) : Promise.resolve(false),
  new Promise((r) => setTimeout(() => r(false), ms)),
]), ms);

const stored = (page) => page.evaluate(async () => {
  if (!(await caches.has("powerkettle-pages-v1"))) return [];
  const keys = await (await caches.open("powerkettle-pages-v1")).keys();
  return keys.map((r) => new URL(r.url).pathname.replace("/power-kettle/", "") || "./").sort();
});

const extra = (page) => page.evaluate(() => document.documentElement.dataset.extra ?? null);

/** Waits (15 s at most) until no worker is installing or waiting and the stored `file` contains `text`. */
const newWorkerStored = (page, file, text) => page.evaluate(async ([file, text]) => {
  for (let i = 0; i < 150; i++) {
    const reg = await navigator.serviceWorker.getRegistration();
    const kept = await caches.match(file);
    if (kept && (await kept.text()).includes(text) && !reg.installing && !reg.waiting) return true;
    await new Promise((r) => setTimeout(r, 100));
  }
  return false;
}, [file, text]);

/** Opens or reloads; returns null on success, else the error's first line. */
const tryTo = async (action) => { try { await action(); return null; } catch (e) { return String(e.message).split("\n")[0]; } };

async function connect(page) {
  await page.click("#connect");
  await page.waitForFunction(() => document.getElementById("conn-state").textContent === "Ready", null, { timeout: 8000 });
}

function pyInfo(file) {
  try {
    return execFileSync("python3", ["-m", "powerkettle", "info", file], {
      env: { ...process.env, PYTHONPATH: REPO, PYTHONDONTWRITEBYTECODE: "1" }, encoding: "utf8",
    });
  } catch (e) { return `EXIT ${e.status}\n${e.stdout}\n${e.stderr}`; }
}

const FILES = ["./", "css/base.css", "index.html", "js/ble.js", "js/format.js", "js/journal.js", "js/protocol.js", "js/rawlog.js", "js/record-page.js", "js/recorder.js", "record.html"];

// ---------------------------------------------------------------------------------------------
const scenarios = {
  async "O1 one visit with a connection, then none: both pages open and the record page works"(browser, site) {
    const ctx = await browser.newContext({ viewport: { width: 412, height: 915 } });
    const { page, logs } = await newPage(ctx);
    await page.goto(`${BASE}/record.html`);
    check(await workerReady(page), "the first visit installs the worker");
    eq(await stored(page), FILES, "the worker has stored the folder, both pages, the style sheet and the scripts");
    check(site.gzipped >= FILES.length, "the server sent them compressed, as GitHub Pages does", String(site.gzipped));
    eq(await page.evaluate(async () => { const r = await caches.match("js/format.js"); return [r.headers.get("content-encoding"), Number(r.headers.get("content-length")) < (await r.text()).length]; }),
      ["gzip", true], "the stored copy carries the compressed answer's headers (encoding, shorter length) with the plain text");

    site.mode = "down";
    eq(await tryTo(() => page.reload()), null, "no connection: reload works");
    let v = await view(page);
    eq([v.title, v.h1, v.state, v.connect], ["Record - Power Kettle", "Record", "Not connected", true], "the record page is there, with Connect");
    await connect(page);
    check(true, "Connect reaches Ready: every script loaded from the stored copy");

    eq(await tryTo(() => page.goto(`${BASE}/`)), null, "no connection: the folder address opens");
    eq((await view(page)).h1, "Power Kettle", "it is the home page");
    await page.click("a[href='record.html']");
    await page.waitForSelector("#connect");
    eq((await view(page)).state, "Not connected", "its link leads to the record page");
    await page.click("a.back");
    await page.waitForSelector("nav.links");
    eq((await view(page)).h1, "Power Kettle", "and Home leads back");
    eq(await tryTo(() => page.goto(`${BASE}/record.html?from=bookmark#top`)), null, "an address with a query and a fragment opens too");
    check((await tryTo(() => page.goto(`${BASE}/flash.html`))) !== null, "the flash page is not kept: it needs a connection (and a computer)");
    eq(logs.filter((l) => /pageerror|no offline support/.test(l)), [], "no page error, no worker warning");
    site.mode = "up";
    await ctx.close();
  },

  async "O2 a deployment shows at the first open with a connection, then also without"(browser, site) {
    const ctx = await browser.newContext({ viewport: { width: 412, height: 915 } });
    const { page, logs } = await newPage(ctx);
    await page.goto(`${BASE}/record.html`);
    check(await workerReady(page), "worker installed");
    await page.reload(); // from here the worker answers
    site.seen();

    site.edit("record.html", "<h1>Record</h1>", "<h1>Record two</h1>");
    site.edit("js/format.js", 'title: "Not connected" }', 'title: "Not connected two" }');
    await page.reload();
    let v = await view(page);
    eq([v.h1, v.state], ["Record two", "Not connected two"], "first reload after the deployment: new page and new script");
    const got = await page.evaluate(() => performance.getEntriesByType("resource").map((e) => ({ file: e.name.split("/power-kettle/")[1], viaWorker: e.workerStart > 0 })));
    eq(got.filter((e) => !e.viaWorker).map((e) => e.file), [], "the page asked the worker for every file (the browser kept no copy of its own)");
    eq(got.length, 8, "eight files: the style sheet and seven scripts");
    eq(logs.filter((l) => /pageerror/.test(l)), [], "no page error");
    const seen = site.seen();
    const ours = seen.filter((r) => FILES.includes(r.path || "./"));
    eq(ours.map((r) => r.path || "./").sort(), FILES, "the reload asked the server for the whole set, each file once");
    check(ours.every((r) => r.conditional), "past the browser's HTTP cache (max-age=600): every request asks the server whether its copy is still good");
    console.log(`       | other requests: ${JSON.stringify(seen.filter((r) => !FILES.includes(r.path || "./")).map((r) => r.path))}`);

    site.mode = "down";
    await page.reload();
    v = await view(page);
    eq([v.h1, v.state], ["Record two", "Not connected two"], "no connection: the new version is the stored one");
    site.mode = "up";
    await ctx.close();
  },

  async "O3 a deployment with a file missing: the stored page stays whole"(browser, site) {
    const ctx = await browser.newContext({ viewport: { width: 412, height: 915 } });
    const { page, logs } = await newPage(ctx);
    await page.goto(`${BASE}/record.html`);
    check(await workerReady(page), "worker installed");
    await page.reload();
    const before = await view(page);

    site.edit("record.html", "<h1>Record</h1>", "<h1>Record three</h1>");
    site.missing.add("js/journal.js");
    await page.reload();
    let v = await view(page);
    eq([v.h1, v.state], [before.h1, before.state], "the page is the old one, not half of the new one");
    await connect(page);
    check(true, "and it works: Connect reaches Ready");
    eq(logs.filter((l) => /pageerror/.test(l)), [], "no page error");

    site.missing.clear();
    await page.reload();
    eq((await view(page)).h1, "Record three", "once the server has every file, the next open shows the new page");
    await ctx.close();
  },

  async "O4 a connection slower than 3 s: the stored page opens after 3 s and stays the stored one"(browser, site) {
    const ctx = await browser.newContext({ viewport: { width: 412, height: 915 } });
    const { page } = await newPage(ctx);
    await page.goto(`${BASE}/record.html`);
    check(await workerReady(page), "worker installed");
    await page.reload();
    const before = (await view(page)).h1;

    site.edit("record.html", "<h1>Record</h1>", "<h1>Record four</h1>");
    site.delayMs = 6000;
    const t0 = Date.now();
    await page.reload();
    const took = Date.now() - t0;
    eq((await view(page)).h1, before, "the stored page opens");
    check(took >= 2900 && took < 5000, "after about 3 s, not after the server's 6 s", `${took} ms`);
    await sleep(4500); // the late answers would be in by now
    site.delayMs = 0;
    site.mode = "down";
    await page.reload();
    eq((await view(page)).h1, before, "the late answers were dropped: the stored set is still the old one");
    site.mode = "up";
    await page.reload();
    eq((await view(page)).h1, "Record four", "with a normal connection the next open shows the new page");
    await ctx.close();
  },

  async "O5 a recording cut off by a reload is offered again without a connection"(browser, site) {
    const ctx = await browser.newContext({ acceptDownloads: true, viewport: { width: 412, height: 915 } });
    const { page } = await newPage(ctx);
    await page.goto(`${BASE}/record.html`);
    check(await workerReady(page), "worker installed");
    await connect(page);
    await page.click("#start");
    await sleep(2600);
    const onScreen = (await view(page)).samples;
    check(onScreen > 600, "recording", String(onScreen));

    site.mode = "down";
    page.once("dialog", (d) => d.accept());
    eq(await tryTo(() => page.reload()), null, "no connection, reload in the middle of the recording: the page opens");
    await page.waitForSelector(".found", { timeout: 8000 });
    const v = await view(page);
    check(/^A recording started .* was not saved \(\d+ kB\)\.$/.test(v.found[0] || ""), "it offers the recording", v.found[0]);
    fs.mkdirSync(OUT, { recursive: true });
    const [dl] = await Promise.all([page.waitForEvent("download", { timeout: 10000 }), page.locator(".found button", { hasText: "Save it" }).click()]);
    const file = path.join(OUT, "O5-recovered.pkraw");
    await dl.saveAs(file);
    const info = pyInfo(file);
    const m = info.match(/samples[^\d]*(\d+)/i);
    check(!info.startsWith("EXIT") && m && Number(m[1]) > 300, "the saved file is readable and holds the recording", `${m && m[1]} samples`);
    site.mode = "up";
    await ctx.close();
  },

  async "O6 a new version of the worker takes over without reloading the open page"(browser, site) {
    const ctx = await browser.newContext({ viewport: { width: 412, height: 915 } });
    const { page } = await newPage(ctx);
    await page.goto(`${BASE}/record.html`);
    check(await workerReady(page), "worker installed");
    await page.reload(); // the page is now under the worker
    check(await page.evaluate(() => !!navigator.serviceWorker.controller), "the page is under the worker");
    await connect(page);
    await page.click("#start");
    await sleep(1200);
    await page.evaluate(() => {
      window.__stay = "here";
      window.__changes = 0;
      navigator.serviceWorker.addEventListener("controllerchange", () => { window.__changes++; });
    });
    const before = (await view(page)).samples;

    fs.appendFileSync(path.join(site.dir, "sw.js"), "\n// a later version\n");
    const result = await page.evaluate(async () => {
      const reg = await navigator.serviceWorker.getRegistration();
      await reg.update();
      for (let i = 0; i < 80 && (reg.installing || reg.waiting || !window.__changes); i++) await new Promise((r) => setTimeout(r, 100));
      return { waiting: !!reg.waiting, installing: !!reg.installing, changes: window.__changes, stay: window.__stay };
    });
    eq(result, { waiting: false, installing: false, changes: 1, stay: "here" }, "the new worker is in charge, nothing waits, and the page was not reloaded");
    await sleep(800);
    const v = await view(page);
    check(v.state === "Recording" && v.samples > before + 200, "the recording went on through the change", `${before} -> ${v.samples}, ${v.state}`);
    await ctx.close();
  },

  async "O8 a deployment right after the very first visit shows at the next reload, whole"(browser, site) {
    const ctx = await browser.newContext({ viewport: { width: 412, height: 915 } });
    const { page, logs } = await newPage(ctx);
    await page.goto(`${BASE}/record.html`); // this load came straight from the server, before any worker
    check(await workerReady(page), "worker installed");
    site.edit("record.html", "<h1>Record</h1>", "<h1>Record two</h1>");
    site.edit("js/format.js", 'title: "Not connected" }', 'title: "Not connected two" }');
    await page.reload();
    const v = await view(page);
    eq([v.h1, v.state], ["Record two", "Not connected two"], "new page and new script, although the browser had fetched the old script seconds ago");
    eq(logs.filter((l) => /pageerror/.test(l)), [], "no page error");
    await ctx.close();
  },

  async "O9 a whole session without a connection, after the browser was closed: open, connect, record, save"(_browser, site) {
    const profile = fs.mkdtempSync(path.join(TMP, "profile-"));
    const options = { acceptDownloads: true, viewport: { width: 412, height: 915 } };
    try {
      // Some time before, with a connection: the record page is opened once. The answers are marked
      // an hour old, so the browser's own HTTP cache (good for ten minutes) cannot be what opens the
      // page later.
      site.ageS = 3600;
      let ctx = await chromium.launchPersistentContext(profile, options);
      let { page } = await newPage(ctx);
      await page.goto(`${BASE}/record.html`);
      check(await workerReady(page), "one visit with a connection: worker installed");
      await ctx.close(); // the browser is closed

      // At the training place: no connection at all, the browser starts again.
      site.mode = "down";
      site.seen();
      ctx = await chromium.launchPersistentContext(profile, options);
      let logs;
      ({ page, logs } = await newPage(ctx));
      eq(await tryTo(() => page.goto(`${BASE}/record.html`)), null, "browser started again, no connection: the record page opens");
      await connect(page);
      check(true, "Connect reaches Ready");
      await page.click("#start");
      await sleep(3000);
      const onScreen = (await view(page)).samples;
      check(onScreen > 800, "three seconds of recording", String(onScreen));
      fs.mkdirSync(OUT, { recursive: true });
      const [dl] = await Promise.all([page.waitForEvent("download", { timeout: 10000 }), page.click("#stop")]);
      const file = path.join(OUT, "O9-session.pkraw");
      await dl.saveAs(file);
      check(/^pk-\d{8}-\d{6}\.pkraw$/.test(dl.suggestedFilename()), "Stop & save hands over a file", dl.suggestedFilename());
      const info = pyInfo(file);
      const m = info.match(/samples[^\d]*(\d+)/i);
      check(!info.startsWith("EXIT") && m && Number(m[1]) > 800, "Python reads it: the recording is whole", `${m && m[1]} samples`);
      eq(logs.filter((l) => /pageerror/.test(l)), [], "no page error");
      await ctx.close();
    } finally {
      site.mode = "up";
      fs.rmSync(profile, { recursive: true, force: true });
    }
  },

  async "O10 an update that adds a script: the page works at once, and without a connection after that"(browser, site) {
    const ctx = await browser.newContext({ viewport: { width: 412, height: 915 } });
    const { page, logs } = await newPage(ctx);
    await page.goto(`${BASE}/record.html`);
    check(await workerReady(page), "worker installed");
    await page.reload(); // under the worker

    // The update: a new script, loaded by the page and listed in the new sw.js.
    fs.writeFileSync(path.join(site.dir, "js/extra.js"), 'document.documentElement.dataset.extra = "loaded";\n');
    site.edit("record.html", "</body>", '<script type="module" src="js/extra.js"></script>\n</body>');
    site.edit("record.html", "<h1>Record</h1>", "<h1>Record ten</h1>");
    site.edit("sw.js", '"js/ble.js", ', '"js/ble.js", "js/extra.js", ');
    await page.reload();
    await page.waitForFunction(() => document.documentElement.dataset.extra, null, { timeout: 5000 }).catch(() => {});
    eq([(await view(page)).h1, await extra(page)], ["Record ten", "loaded"], "first open after the update: the new page with its new script (which the old worker leaves to the server)");
    check(await newWorkerStored(page, "js/extra.js", "loaded"), "the browser fetched the new sw.js by itself; the new worker took over and stored the new script");
    eq(await stored(page), [...FILES, "js/extra.js"].sort(), "the stored set is the new one");

    site.mode = "down";
    eq(await tryTo(() => page.reload()), null, "no connection: the page opens");
    await page.waitForFunction(() => document.documentElement.dataset.extra, null, { timeout: 5000 }).catch(() => {});
    eq([(await view(page)).h1, await extra(page)], ["Record ten", "loaded"], "the new page, with its new script from the stored set");
    eq(logs.filter((l) => /pageerror/.test(l)), [], "no page error");
    site.mode = "up";
    await ctx.close();
  },

  async "O11 an update that removes a script: the previous page once more, then the new one"(browser, site) {
    // Before the first visit, the site has one script more.
    fs.writeFileSync(path.join(site.dir, "js/extra.js"), 'document.documentElement.dataset.extra = "loaded";\n');
    site.edit("record.html", "</body>", '<script type="module" src="js/extra.js"></script>\n</body>');
    site.edit("sw.js", '"js/ble.js", ', '"js/ble.js", "js/extra.js", ');
    const ctx = await browser.newContext({ viewport: { width: 412, height: 915 } });
    const { page, logs } = await newPage(ctx);
    await page.goto(`${BASE}/record.html`);
    check(await workerReady(page), "worker installed");
    await page.reload(); // under the worker
    await page.waitForFunction(() => document.documentElement.dataset.extra, null, { timeout: 5000 }).catch(() => {});
    eq([(await view(page)).h1, await extra(page)], ["Record", "loaded"], "before: the page with its extra script");

    // The update takes the script away again.
    fs.rmSync(path.join(site.dir, "js/extra.js"));
    site.edit("record.html", '<script type="module" src="js/extra.js"></script>\n</body>', "</body>");
    site.edit("record.html", "<h1>Record</h1>", "<h1>Record eleven</h1>");
    site.edit("sw.js", '"js/ble.js", "js/extra.js", ', '"js/ble.js", ');
    await page.reload();
    await page.waitForFunction(() => document.documentElement.dataset.extra, null, { timeout: 5000 }).catch(() => {});
    eq([(await view(page)).h1, await extra(page)], ["Record", "loaded"], "first open after the update: the previous page, whole (the old worker cannot complete its set)");
    await connect(page);
    check(true, "and it works: Connect reaches Ready");
    check(await newWorkerStored(page, "record.html", "Record eleven"), "the browser fetched the new sw.js by itself; the new worker took over with the new set");

    await page.reload();
    eq([(await view(page)).h1, await extra(page)], ["Record eleven", null], "next open: the new page");
    site.mode = "down";
    eq(await tryTo(() => page.reload()), null, "no connection: the page opens");
    eq([(await view(page)).h1, await extra(page)], ["Record eleven", null], "the new page");
    eq(logs.filter((l) => /pageerror/.test(l)), [], "no page error");
    site.mode = "up";
    await ctx.close();
  },

  async "O12 the way back: an sw.js that only unregisters takes the worker away"(browser, site) {
    const ctx = await browser.newContext({ viewport: { width: 412, height: 915 } });
    const { page, logs } = await newPage(ctx);
    await page.goto(`${BASE}/record.html`);
    check(await workerReady(page), "worker installed");
    await page.reload(); // under the worker
    check(await page.evaluate(() => !!navigator.serviceWorker.controller), "the page is under the worker");

    // The site takes the worker away: sw.js only unregisters, and the page no longer registers it.
    fs.writeFileSync(path.join(site.dir, "sw.js"), "self.registration.unregister();\n");
    site.edit("js/record-page.js", 'navigator.serviceWorker?.register("sw.js").catch((err) => console.warn("no offline support", err));', "");
    site.edit("record.html", "<h1>Record</h1>", "<h1>Record twelve</h1>");
    await page.reload(); // the old worker answers this one; the browser then fetches the new sw.js by itself
    const gone = await page.evaluate(async () => {
      for (let i = 0; i < 150; i++) {
        if (!(await navigator.serviceWorker.getRegistration())) return true;
        await new Promise((r) => setTimeout(r, 100));
      }
      return false;
    });
    check(gone, "after one opening with a connection the worker is gone");
    site.seen();
    await page.reload();
    eq((await view(page)).h1, "Record twelve", "the page opens, from the server");
    check(site.seen().some((r) => r.path === "record.html" && r.dest === "document"), "the browser asked the server for the page itself");
    await sleep(1500);
    eq(await page.evaluate(async () => (await navigator.serviceWorker.getRegistrations()).length), 0, "and no worker comes back");
    site.mode = "down";
    check((await tryTo(() => page.reload({ timeout: 8000 }))) !== null, "without a connection the page no longer opens: nothing hands out the copy");
    eq(logs.filter((l) => /pageerror/.test(l)), [], "no page error");
    site.mode = "up";
    await ctx.close();
  },

  async "O13 a worker that fails every opening is replaced by a repaired sw.js"(browser, site) {
    const ctx = await browser.newContext({ viewport: { width: 412, height: 915 } });
    const { page } = await newPage(ctx);
    await page.goto(`${BASE}/record.html`);
    check(await workerReady(page), "worker installed");
    await page.reload(); // under the worker
    const good = fs.readFileSync(path.join(site.dir, "sw.js"), "utf8");

    // A later, broken worker is published: it fails every page it is asked for.
    const broken = good.replace("async function answer(request) {", 'async function answer(request) {\n  if (request.mode === "navigate") throw new Error("broken worker");');
    check(broken !== good, "(the broken worker differs from the good one)");
    fs.writeFileSync(path.join(site.dir, "sw.js"), broken);
    await page.reload(); // the good worker answers this one; the browser then fetches the broken sw.js
    const tookOver = await page.evaluate(() => new Promise((resolve) => {
      navigator.serviceWorker.addEventListener("controllerchange", () => resolve(true));
      setTimeout(() => resolve(false), 15000);
    }));
    check(tookOver, "the broken worker took over");
    check((await tryTo(() => page.goto(`${BASE}/record.html`, { timeout: 8000 }))) !== null, "the page does not open any more, even with a connection");

    // The repair is published.
    fs.writeFileSync(path.join(site.dir, "sw.js"), `${good}\n// repaired\n`);
    const first = await tryTo(() => page.goto(`${BASE}/record.html`, { timeout: 8000 }));
    console.log(`       | first opening after the repair: ${first === null ? "opens" : "fails"}`);
    await sleep(5000); // the browser fetches sw.js by itself after an opening, also after one that failed
    eq(await tryTo(() => page.goto(`${BASE}/record.html`, { timeout: 8000 })), null, "at the second opening at the latest the page opens again");
    eq((await view(page)).h1, "Record", "the record page");
    await connect(page);
    check(true, "and it works: Connect reaches Ready");
    await ctx.close();
  },

  async "O7 a browser that refuses the worker: the page works as before"(browser) {
    const ctx = await browser.newContext({ serviceWorkers: "block", viewport: { width: 412, height: 915 } });
    const { page, logs } = await newPage(ctx);
    await page.goto(`${BASE}/record.html`);
    await connect(page);
    check(true, "Connect reaches Ready");
    eq(logs.filter((l) => /pageerror/.test(l)), [], "no page error");
    console.log(`       | console: ${JSON.stringify(logs.filter((l) => /offline|worker/i.test(l)))}`);
    await ctx.close();
  },
};

/** A port nothing listens on. */
const freePort = () => new Promise((resolve) => {
  const probe = http.createServer().listen(0, "127.0.0.1", () => { const { port } = probe.address(); probe.close(() => resolve(port)); });
});

(async () => {
  PORT ||= await freePort();
  BASE = `http://127.0.0.1:${PORT}/power-kettle`;
  const browser = await chromium.launch();
  for (const [name, fn] of Object.entries(scenarios)) {
    if (only && !only.test(name)) continue;
    console.log(`\n== ${name}`);
    const site = makeSite();
    await new Promise((r) => site.server.listen(PORT, "127.0.0.1", r));
    try { await fn(browser, site); } catch (e) { failures++; console.log(`  FAIL scenario threw: ${String(e.stack).split("\n").slice(0, 4).join("\n")}`); }
    site.server.closeAllConnections();
    await new Promise((r) => site.server.close(r));
    fs.rmSync(path.dirname(site.dir), { recursive: true, force: true });
  }
  await browser.close();
  fs.rmSync(TMP, { recursive: true, force: true });
  console.log(`\n${failures === 0 ? "ALL PASSED" : failures + " FAILURE(S)"}`);
  process.exit(failures ? 1 : 0);
})();
