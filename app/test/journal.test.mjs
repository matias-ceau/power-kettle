import test from "node:test";
import assert from "node:assert/strict";
import { Journal } from "../js/journal.js";
import { RawLogWriter, TYPE } from "../js/rawlog.js";

// The storage the journal writes to, kept in memory. Same five methods as the IndexedDB store in
// journal.js. `fail` names methods that reject, as a full or unavailable storage would.
function memoryStore(fail = new Set()) {
  const sessions = new Map();
  const chunks = [];
  const guard = (name) => { if (fail.has(name)) throw new Error(`storage: ${name} failed`); };
  return {
    fail, chunks,
    async put(session) { guard("put"); sessions.set(session.id, { ...session }); },
    async append(session, bytes) { // `session` is the record after this piece, as in journal.js
      guard("append");
      chunks.push({ session: session.id, offset: session.size - bytes.length, bytes: bytes.slice() });
      sessions.set(session.id, { ...session });
    },
    async sessions() { guard("sessions"); return [...sessions.values()].map((s) => ({ ...s })); },
    async read(id) {
      guard("read");
      return chunks.filter((c) => c.session === id).sort((a, b) => a.offset - b.offset).map((c) => c.bytes);
    },
    async remove(id) {
      guard("remove");
      sessions.delete(id);
      for (let i = chunks.length - 1; i >= 0; i--) if (chunks[i].session === id) chunks.splice(i, 1);
    },
  };
}

// navigator.locks of one browser, shared by its tabs: a lock is held until its callback's promise
// settles. A page that goes away releases its locks; dropTab() does that for a set of lock names.
function browserLocks() {
  const held = new Set();
  return {
    held,
    request(name, callback) {
      held.add(name);
      return Promise.resolve(callback()).finally(() => held.delete(name));
    },
    async query() { return { held: [...held].map((name) => ({ name })) }; },
  };
}

const T0 = Date.UTC(2026, 11, 11, 9, 0, 0);
const bytes = (...b) => Uint8Array.of(...b);
const tick = () => new Promise((r) => setImmediate(r));

test("pieces are stored in the order handed over and read back joined", async () => {
  const store = memoryStore();
  const j = new Journal(store);
  j.begin(T0);
  j.add([bytes(1, 2), bytes(3)]);
  await j.flush(T0 + 1000);
  j.add([bytes(4)]);
  j.add([bytes(5, 6)]);
  await j.flush(T0 + 2000);
  assert.deepEqual([...await j.read(T0)], [1, 2, 3, 4, 5, 6]);
  assert.equal(store.chunks.length, 2); // one stored piece per flush
  const [s] = await j.list();
  assert.deepEqual(s, { id: T0, startedMs: T0, updatedMs: T0 + 2000, size: 6, saved: false, name: null });
});

test("flushes asked for while the storage is still busy end up as one piece, in order", async () => {
  const store = memoryStore();
  const j = new Journal(store);
  j.begin(T0);
  j.add([bytes(1)]);
  j.flush(T0 + 1000);
  j.add([bytes(2)]);
  j.flush(T0 + 2000);
  j.add([bytes(3)]);
  await j.flush(T0 + 3000);
  assert.deepEqual([...await j.read(T0)], [1, 2, 3]);
  assert.equal(store.chunks.length, 1);
  const [s] = await j.list();
  assert.equal(s.size, 3);
  assert.equal(s.updatedMs, T0 + 3000);
});

test("a flush with nothing new stores nothing", async () => {
  const store = memoryStore();
  const j = new Journal(store);
  j.begin(T0);
  await j.flush(T0 + 1000);
  j.add([]);
  await j.flush(T0 + 2000);
  assert.equal(store.chunks.length, 0);
});

test("a recording that was never stopped is found by the next page load, as a valid file", async () => {
  const store = memoryStore();
  const writer = new RawLogWriter({ app: "t" });
  const j = new Journal(store);
  j.begin(T0);
  for (let i = 0; i < 5; i++) {
    writer.add(TYPE.IMU, 1000 + i, new Uint8Array(20).fill(i));
    if (i === 2) writer.add(TYPE.MARKER, 1002.5, new TextEncoder().encode("snatch L"));
    j.add(writer.takeNew());
    await j.flush(T0 + 1000 * (i + 1));
  }
  writer.add(TYPE.IMU, 2000, new Uint8Array(20)); // arrives after the last flush, then the page dies

  const next = new Journal(store); // the page after a reload
  const found = await next.list();
  assert.equal(found.length, 1);
  assert.equal(found[0].saved, false);
  const recovered = await next.read(found[0].id);
  const whole = writer.toBytes();
  assert.equal(recovered.length, found[0].size);
  assert.equal(recovered.length, whole.length - 31); // all but the one record that was never flushed
  assert.deepEqual(recovered, whole.subarray(0, recovered.length)); // a prefix of whole records
});

test("begin lets go of recordings a save was started for, and keeps unsaved ones", async () => {
  const store = memoryStore();
  const first = new Journal(store);
  first.begin(T0);
  first.add([bytes(1)]);
  await first.flush(T0 + 1000); // never saved: the page died

  const second = new Journal(store);
  second.begin(T0 + 100_000);
  second.add([bytes(2)]);
  second.flush(T0 + 101_000);
  await second.markSaved(T0 + 100_000, "pk-a.pkraw");
  assert.deepEqual((await second.list()).map((s) => [s.id, s.saved, s.name]),
    [[T0, false, null], [T0 + 100_000, true, "pk-a.pkraw"]]);

  second.begin(T0 + 200_000); // the next Start
  second.add([bytes(3)]);
  await second.flush(T0 + 201_000);
  const left = await new Journal(store).list();
  assert.deepEqual(left.map((s) => s.id), [T0, T0 + 200_000]); // the saved one is gone
  assert.deepEqual([...await second.read(T0)], [1]);
});

test("markSaved works for a recording found after a reload", async () => {
  const store = memoryStore();
  const j = new Journal(store);
  j.begin(T0);
  j.add([bytes(1)]);
  await j.flush(T0 + 1000);
  const next = new Journal(store);
  await next.markSaved(T0, "pk-x-recovered.pkraw");
  const [s] = await next.list();
  assert.equal(s.saved, true);
  assert.equal(s.name, "pk-x-recovered.pkraw");
  assert.equal(s.size, 1);
});

test("a recording with nothing in it (the start failed) is not offered, and is cleaned up", async () => {
  const store = memoryStore();
  const j = new Journal(store);
  j.begin(T0);
  await j.flush(T0 + 1000);
  assert.deepEqual(await new Journal(store).list(), []);
  assert.deepEqual(await store.sessions(), []);
});

test("a recording another tab is still writing is not offered until that tab stops or goes away", async () => {
  const store = memoryStore();
  const locks = browserLocks();
  const recordingTab = new Journal(store, undefined, locks);
  recordingTab.begin(T0);
  recordingTab.add([bytes(1)]);
  await recordingTab.flush(T0 + 1000);
  const otherTab = new Journal(store, undefined, locks);
  assert.deepEqual(await otherTab.list(), []);
  recordingTab.end(); // Stop
  await tick();
  assert.equal((await otherTab.list()).length, 1);

  recordingTab.begin(T0 + 5000);
  recordingTab.add([bytes(2)]);
  await recordingTab.flush(T0 + 6000);
  assert.deepEqual((await otherTab.list()).map((s) => s.id), [T0]);
  locks.held.clear(); // the recording tab is reloaded or killed: the browser drops its locks
  assert.deepEqual((await otherTab.list()).map((s) => s.id), [T0, T0 + 5000]); // found at once
});

test("a start that has written nothing yet is not cleaned away under the tab that records it", async () => {
  const store = memoryStore();
  const locks = browserLocks();
  const recordingTab = new Journal(store, undefined, locks);
  await recordingTab.begin(T0);
  assert.deepEqual(await new Journal(store, undefined, locks).list(), []);
  assert.equal((await store.sessions()).length, 1);
});

test("discard removes the recording and its pieces", async () => {
  const store = memoryStore();
  const j = new Journal(store);
  j.begin(T0);
  j.add([bytes(1, 2, 3)]);
  await j.flush(T0 + 1000);
  await j.discard(T0);
  assert.deepEqual(await j.list(), []);
  assert.equal(store.chunks.length, 0);
  assert.equal(await j.read(T0), null);
});

test("storage errors never reach the caller: they go to onError and recording carries on", async () => {
  const store = memoryStore(new Set(["append"]));
  const errors = [];
  const j = new Journal(store, (err) => errors.push(err.message));
  j.begin(T0);
  j.add([bytes(1)]);
  await j.flush(T0 + 1000); // resolves although the write failed
  assert.deepEqual(errors, ["storage: append failed"]);
  j.add([bytes(2)]);
  await j.flush(T0 + 2000);
  assert.equal(errors.length, 1); // said once; the copy of this recording has ended
});

test("after a failed write the copy ends there: nothing is stored behind a hole", async () => {
  const store = memoryStore();
  const append = store.append;
  let slowFailure = null; // when set: the next write is under way for a while, then fails
  store.append = async (...args) => {
    if (!slowFailure) return append(...args);
    const { underWay, fail } = slowFailure;
    slowFailure = null;
    underWay();
    await fail;
    throw new Error("storage: append failed");
  };
  const j = new Journal(store);
  j.begin(T0);
  j.add([bytes(1, 2)]);
  await j.flush(T0 + 1000);

  let failNow;
  const started = new Promise((underWay) => {
    slowFailure = { underWay, fail: new Promise((resolve) => { failNow = resolve; }) };
  });
  j.add([bytes(3)]);
  j.flush(T0 + 2000); // this write will fail
  await started;
  j.add([bytes(4)]);
  const next = j.flush(T0 + 3000); // asked for while the failing write is under way
  failNow();
  await next; // the storage works again by now
  j.add([bytes(5)]);
  await j.flush(T0 + 4000);
  assert.deepEqual([...await j.read(T0)], [1, 2]); // the file up to a record: not 1 2 4, not 1 2 5

  // The page saved the whole recording from memory. The shorter copy is not that file.
  await j.markSaved(T0, "pk-a.pkraw");
  const [s] = await new Journal(store).list();
  assert.deepEqual([s.size, s.saved, s.name], [2, false, null]);

  j.begin(T0 + 200_000); // the next recording gets its copy again
  j.add([bytes(6)]);
  await j.flush(T0 + 201_000);
  assert.deepEqual([...await j.read(T0 + 200_000)], [6]);
  assert.deepEqual([...await j.read(T0)], [1, 2]); // and the unsaved shorter copy is still there
});

test("the last pieces of a recording are still written after the next one has begun", async () => {
  const store = memoryStore();
  const j = new Journal(store);
  j.begin(T0);
  j.add([bytes(1)]);
  j.flush(T0 + 1000);
  j.add([bytes(2)]);
  j.flush(T0 + 2000); // not yet written when ...
  j.begin(T0 + 5000); // ... the next recording begins
  j.add([bytes(9)]);
  await j.flush(T0 + 6000);
  assert.deepEqual([...await j.read(T0)], [1, 2]);
  assert.deepEqual([...await j.read(T0 + 5000)], [9]);
});

test("storage that cannot be opened: every call still resolves", async () => {
  const errors = [];
  const j = new Journal(Promise.reject(new Error("no IndexedDB")), (err) => errors.push(err.message));
  j.begin(T0);
  j.add([bytes(1)]);
  await j.flush(T0 + 1000);
  await j.markSaved(T0, "x");
  assert.deepEqual(await j.list(), []);
  assert.equal(await j.read(T0), null);
  await j.discard(T0);
  assert.ok(errors.length >= 1);
  assert.ok(errors.every((m) => m === "no IndexedDB"));
});

test("takeNew hands out each chunk of the writer once, the file header first", () => {
  const w = new RawLogWriter({ app: "t" });
  const head = w.takeNew();
  assert.equal(head.length, 1);
  assert.deepEqual(head[0], w.toBytes());
  assert.deepEqual(w.takeNew(), []);
  w.add(TYPE.MARKER, 1, bytes(65));
  w.add(TYPE.MARKER, 2, bytes(66));
  const fresh = w.takeNew();
  assert.equal(fresh.length, 2);
  assert.deepEqual(w.takeNew(), []);
  const joined = new Uint8Array([...head[0], ...fresh[0], ...fresh[1]]);
  assert.deepEqual(joined, w.toBytes()); // nothing is removed from the writer
});
