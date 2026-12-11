// Service worker: keeps a copy of the home page and the record page, so that both open without a
// connection once they have been opened with one. Registered by js/record-page.js.

const STORE = "powerkettle-pages-v1";

// The folder itself, both pages, and everything they load. test/offline.test.mjs compares this
// list with the files on disk.
const FILES = [
  "./", "index.html", "record.html", "css/base.css",
  "js/ble.js", "js/format.js", "js/journal.js", "js/protocol.js", "js/rawlog.js", "js/record-page.js", "js/recorder.js",
];
const ADDRESSES = FILES.map((file) => new URL(file, self.location).href);

// How long a page that is being opened waits for the server before it opens from the stored files.
const NETWORK_WAIT_MS = 3000;

/**
 * Replaces the stored files with what the server has now. All or nothing: addAll stores only after
 * every file has arrived whole. `httpCache` is "reload" or "no-cache"; both get past the browser's
 * HTTP cache, which would otherwise hand back files up to ten minutes old.
 */
async function refresh(httpCache, waitMs) {
  const store = await caches.open(STORE);
  const stop = new AbortController();
  const timer = waitMs ? setTimeout(() => stop.abort(), waitMs) : null;
  try {
    await store.addAll(ADDRESSES.map((address) => new Request(address, { cache: httpCache, signal: stop.signal })));
  } finally {
    clearTimeout(timer);
  }
}

self.addEventListener("install", (event) => {
  // skipWaiting: a new version of this file takes over at once. Without it, it would wait until
  // every tab of the site is closed, which on a phone can be never.
  event.waitUntil(refresh("reload").then(() => self.skipWaiting()));
});

self.addEventListener("fetch", (event) => {
  const { request } = event;
  if (request.method !== "GET" || !ADDRESSES.includes(request.url.split(/[?#]/)[0])) return; // not ours: the browser does it
  event.respondWith(answer(request));
});

async function answer(request) {
  try {
    // A page is being opened: get the new files first, so that an update shows at once. Without a
    // connection, or when the server has no complete set, the stored files stay as they are.
    if (request.mode === "navigate") await refresh("no-cache", NETWORK_WAIT_MS).catch(() => {});
    const store = await caches.open(STORE);
    const stored = await store.match(request, { ignoreSearch: true });
    if (stored) return notToKeep(stored);
  } catch {
    // The browser refused storage. The network still works.
  }
  return fetch(request);
}

/**
 * The stored file, marked "no-store". The server marks every file as good for ten minutes; a
 * browser that believed that would reuse its own copy of a script without asking here, and a
 * reload after an update would run old scripts with the new page.
 */
function notToKeep(stored) {
  const headers = new Headers(stored.headers);
  headers.set("Cache-Control", "no-store");
  return new Response(stored.body, { status: stored.status, statusText: stored.statusText, headers });
}
