import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { fileURLToPath } from "node:url";

// sw.js is the service worker that lets the pages open without a connection. These tests run the
// real file with node:vm inside a pretend browser: a server, a cache store and a clock.

const APP = path.dirname(path.dirname(fileURLToPath(import.meta.url)));
const SITE = "https://kettle.test/power-kettle/";
const at = (file) => new URL(file, SITE).href;
const NAVIGATE = { mode: "navigate" }; // the browser opening or reloading a page

// What the worker has to keep: the folder itself, both pages, every style sheet and every script.
const onDisk = [
  "./", "index.html", "record.html",
  ...fs.readdirSync(path.join(APP, "css")).filter((f) => f.endsWith(".css")).map((f) => `css/${f}`),
  ...fs.readdirSync(path.join(APP, "js")).filter((f) => f.endsWith(".js")).map((f) => `js/${f}`),
].sort();

/** Lets every promise chain that needs no timer run to its end. */
async function settle() {
  for (let i = 0; i < 5; i++) await new Promise((resolve) => setImmediate(resolve));
}

/** "pending", "answered" or "failed", once everything that can happen without a timer has happened. */
async function stateOf(promise) {
  let state = "pending";
  promise.then(() => { state = "answered"; }, () => { state = "failed"; });
  await settle();
  return state;
}

const text = async (answer) => (await answer).text();

/** Timers that only run when a test advances the time. */
function clock() {
  let now = 0;
  let last = 0;
  const timers = new Map();
  return {
    setTimeout(fn, ms) { timers.set(++last, { due: now + ms, fn }); return last; },
    clearTimeout(id) { timers.delete(id); },
    async advance(ms) {
      await settle(); // timers that are about to be set are set at the present time
      const end = now + ms;
      for (;;) {
        const next = [...timers].filter(([, t]) => t.due <= end).sort((a, b) => a[1].due - b[1].due)[0];
        if (!next) break;
        timers.delete(next[0]);
        now = next[1].due;
        next[1].fn();
        await settle();
      }
      now = end;
      await settle();
    },
  };
}

const typeOf = (file) => (file.endsWith(".js") ? "application/javascript; charset=utf-8"
  : file.endsWith(".css") ? "text/css; charset=utf-8" : "text/html; charset=utf-8");

/**
 * The server and the connection to it. A file's content names the file and the deployed version;
 * the headers are the ones GitHub Pages sends.
 */
function server(time) {
  const net = {
    version: "v1",      // what is deployed
    down: false,        // no connection: every request fails at once
    delayMs: 0,         // every answer is this late
    missing: new Set(), // files the server answers 404 for
    asked: [],          // {file, cache} of every request that reached the network
    async fetch(input, init = {}) {
      const address = typeof input === "string" ? input : input.url;
      const signal = init.signal ?? input.signal;
      const file = address.startsWith(SITE) ? address.slice(SITE.length).split(/[?#]/)[0] || "./" : address;
      net.asked.push({ file, cache: init.cache ?? input.cache });
      if (net.down) throw new TypeError("Failed to fetch");
      if (net.delayMs) {
        await new Promise((resolve, reject) => {
          const timer = time.setTimeout(resolve, net.delayMs);
          signal?.addEventListener("abort", () => { time.clearTimeout(timer); reject(signal.reason); });
        });
      }
      if (signal?.aborted) throw signal.reason;
      if (net.missing.has(file)) return new Response("not found", { status: 404 });
      return new Response(`${file} ${net.version}`, { headers: { "Content-Type": typeOf(file), "Cache-Control": "max-age=600" } });
    },
  };
  return net;
}

/** The browser's cache store, with the Cache API's rules that matter here. */
function cacheStore(net) {
  const caches = new Map(); // cache name -> Map(address -> {body, headers})
  const addressOf = (request) => (typeof request === "string" ? request : request.url);
  return {
    refuse: false, // the browser refuses storage
    async open(name) {
      if (this.refuse) throw new Error("storage refused");
      if (!caches.has(name)) caches.set(name, new Map());
      const entries = caches.get(name);
      return {
        // Cache.addAll: every answer is fetched and read to its end before anything is stored, and
        // an answer that is not 2xx fails the whole call.
        async addAll(requests) {
          const fetched = await Promise.all(requests.map(async (request) => {
            const response = await net.fetch(request);
            if (!response.ok) throw new TypeError(`${addressOf(request)}: status ${response.status}`);
            return [addressOf(request), { body: await response.text(), headers: [...response.headers] }];
          }));
          for (const [address, entry] of fetched) entries.set(address, entry);
        },
        async put(request, response) {
          entries.set(addressOf(request), { body: await response.text(), headers: [...response.headers] });
        },
        async match(request, options = {}) {
          const address = options.ignoreSearch ? addressOf(request).split(/[?#]/)[0] : addressOf(request).split("#")[0];
          const entry = entries.get(address);
          return entry && new Response(entry.body, { headers: entry.headers });
        },
      };
    },
  };
}

/** A browser with the site's server behind it. `start()` runs sw.js, as the browser does for a new worker. */
function browser() {
  const time = clock();
  const net = server(time);
  const caches = cacheStore(net);
  const start = () => {
    const listeners = {};
    const scope = {
      location: new URL("sw.js", SITE), caches, fetch: net.fetch,
      setTimeout: time.setTimeout, clearTimeout: time.clearTimeout,
      URL, Request, Response, Headers, AbortController, console,
      tookOver: false, // skipWaiting() was called: the worker does not wait for open pages to close
      addEventListener(type, listener) { listeners[type] = listener; },
      async skipWaiting() { scope.tookOver = true; },
    };
    scope.self = scope;
    vm.runInNewContext(fs.readFileSync(path.join(APP, "sw.js"), "utf8"), scope, { filename: "sw.js" });
    const lifecycle = async (type) => {
      const waits = [];
      listeners[type]?.({ waitUntil: (promise) => waits.push(promise) });
      await Promise.all(waits);
    };
    return {
      scope,
      /** Rejects when the install fails, as the browser then discards the worker. */
      install: () => lifecycle("install"),
      /**
       * A page asks for `file`. Returns the worker's answer (a promise), or null when the worker
       * leaves the request to the browser. As in a browser, the worker must decide before its
       * listener returns.
       */
      request(file, { mode = "no-cors", method = "GET" } = {}) {
        let answer = null;
        let dispatching = true;
        listeners.fetch?.({
          request: { url: at(file), method, mode },
          respondWith(promise) {
            if (!dispatching) throw new Error("respondWith() after the fetch event was dispatched");
            answer = Promise.resolve(promise);
          },
          waitUntil() {},
        });
        dispatching = false;
        return answer;
      },
    };
  };
  return { time, net, caches, start };
}

/** A browser whose worker has installed while version v1 was deployed. */
async function installed() {
  const b = browser();
  const worker = b.start();
  await worker.install();
  b.net.asked.length = 0;
  return { ...b, worker };
}

test("the install asks for exactly the files on disk, past the browser's HTTP cache, then takes over", async () => {
  const b = browser();
  const worker = b.start();
  await worker.install();
  assert.deepEqual(b.net.asked.map((a) => a.file).sort(), onDisk);
  assert.deepEqual([...new Set(b.net.asked.map((a) => a.cache))], ["reload"]);
  assert.equal(worker.scope.tookOver, true);
});

test("the two pages, the style sheets and the scripts load nothing from another site", () => {
  const outside = /(?:src|href)\s*=\s*["']\s*(?:[a-z][a-z0-9+.-]*:)?\/\/[^"']*|url\(\s*["']?\s*(?:[a-z][a-z0-9+.-]*:)?\/\/[^)]*|@import\s+["'][^"']*|\b(?:from|import)\s*\(?\s*["'](?:[a-z][a-z0-9+.-]*:)?\/\/[^"']*/gi;
  for (const file of onDisk.filter((f) => f !== "./")) {
    assert.deepEqual(fs.readFileSync(path.join(APP, file), "utf8").match(outside) ?? [], [], file);
  }
});

test("after the install every file is answered without a connection", async () => {
  const { net, worker } = await installed();
  net.down = true;
  for (const file of onDisk) {
    const page = file === "./" || file.endsWith(".html");
    assert.equal(await text(worker.request(file, page ? NAVIGATE : {})), `${file} v1`);
  }
});

test("an install that cannot get every file fails, stores nothing and does not take over", async () => {
  const b = browser();
  b.net.missing.add("js/format.js");
  const worker = b.start();
  await assert.rejects(worker.install());
  assert.equal(worker.scope.tookOver, false);
  b.net.down = true; // only a stored copy could answer now
  await assert.rejects(worker.request("record.html", NAVIGATE));
});

test("without a connection a page opens from the stored set at once", async () => {
  const { net, worker } = await installed();
  net.down = true;
  const answer = worker.request("record.html", NAVIGATE);
  assert.equal(await stateOf(answer), "answered"); // no timer had to run
  assert.equal(await text(answer), "record.html v1");
});

test("with a connection, opening a page first replaces the whole set: page and scripts are the new ones", async () => {
  const { net, worker } = await installed();
  net.version = "v2"; // a deployment
  assert.equal(await text(worker.request("record.html", NAVIGATE)), "record.html v2");
  assert.deepEqual(net.asked.map((a) => a.file).sort(), onDisk);
  assert.deepEqual([...new Set(net.asked.map((a) => a.cache))], ["no-cache"]); // past the HTTP cache
  net.down = true;
  assert.equal(await text(worker.request("js/format.js")), "js/format.js v2");
  assert.equal(await text(worker.request("css/base.css")), "css/base.css v2");
  assert.equal(await text(worker.request("index.html", NAVIGATE)), "index.html v2");
});

test("scripts and style sheets come from the stored set and never ask the network", async () => {
  const { net, worker } = await installed();
  net.version = "v2"; // deployed while a page of the stored set is open
  assert.equal(await text(worker.request("js/format.js", { mode: "cors" })), "js/format.js v1");
  assert.equal(await text(worker.request("css/base.css")), "css/base.css v1");
  assert.deepEqual(net.asked, []);
});

test("a stored file is handed out as no-store, with its type: the browser has to ask the worker every time", async () => {
  // GitHub Pages says max-age=600. A browser that believed it would keep its own copy of a script
  // for ten minutes, and run it with the page of a later deployment.
  const { worker } = await installed();
  for (const [file, how] of [["record.html", NAVIGATE], ["js/format.js", {}], ["css/base.css", {}]]) {
    const answer = await worker.request(file, how);
    assert.equal(answer.status, 200, file);
    assert.equal(answer.headers.get("cache-control"), "no-store", file);
    assert.equal(answer.headers.get("content-type"), typeOf(file), file);
    assert.equal(await answer.text(), `${file} v1`);
  }
});

test("a deployment with a file missing changes nothing: the page opens from the old set, whole", async () => {
  const { net, worker } = await installed();
  net.version = "v2";
  net.missing.add("js/journal.js");
  assert.equal(await text(worker.request("record.html", NAVIGATE)), "record.html v1");
  net.down = true;
  for (const file of onDisk) {
    assert.equal(await text(worker.request(file)), `${file} v1`);
  }
});

test("with a connection slower than 3 s the page opens from the stored set after 3 s, and the set stays as it was", async () => {
  const { time, net, worker } = await installed();
  net.version = "v2";
  net.delayMs = 5000;
  const answer = worker.request("record.html", NAVIGATE);
  await time.advance(2999);
  assert.equal(await stateOf(answer), "pending");
  await time.advance(1);
  assert.equal(await stateOf(answer), "answered");
  assert.equal(await text(answer), "record.html v1");
  await time.advance(10000); // the late answers would have arrived by now
  net.delayMs = 0;
  net.down = true;
  assert.equal(await text(worker.request("js/format.js")), "js/format.js v1");
  assert.equal(await text(worker.request("record.html", NAVIGATE)), "record.html v1");
});

test("a page address with a query or a fragment is answered like the page", async () => {
  const { net, worker } = await installed();
  net.down = true;
  assert.equal(await text(worker.request("record.html?from=home", NAVIGATE)), "record.html v1");
  assert.equal(await text(worker.request("record.html#markers", NAVIGATE)), "record.html v1");
  assert.equal(await text(worker.request("?source=bookmark", NAVIGATE)), "./ v1");
});

test("everything else is left to the browser: other files, other sites, anything but GET", async () => {
  const { worker } = await installed();
  const others = [
    "flash.html", "firmware/manifest.json", "firmware/merged.bin", "sw.js", "test/format.test.mjs",
    "https://unpkg.com/esp-web-tools@10.4.0/dist/web/install-button.js?module",
    "https://elsewhere.test/power-kettle/record.html",
  ];
  for (const file of others) assert.equal(worker.request(file, NAVIGATE), null, file);
  assert.equal(worker.request("record.html", { method: "POST" }), null);
});

test("when the browser refuses storage, the page still loads from the network", async () => {
  const { net, caches, worker } = await installed();
  caches.refuse = true;
  net.version = "v2";
  assert.equal(await text(worker.request("record.html", NAVIGATE)), "record.html v2");
  assert.equal(await text(worker.request("js/format.js")), "js/format.js v2");
});
