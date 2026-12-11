// Safety copy of the recording in progress, kept in the browser's own storage (IndexedDB).
//
// The page holds a recording in memory and writes the file at "Stop & save". Until then a reload,
// a tab the phone discarded, a crash or an empty battery would lose all of it. While recording,
// the page hands the journal the new records about once a second (and at once when the page is
// hidden); after a mishap the next page load finds them and offers the recording again.
//
// A .pkraw cut after any whole record is still a valid file, so the pieces are stored as they come
// and joined in order. Nothing here may disturb the recording itself: no method throws or
// rejects. Storage errors are passed to onError and the recording carries on in memory.

// While a recording is being written its page holds a Web Lock of this name plus the recording's
// id, so that a second tab does not offer (or discard) a recording that is still running. The
// browser releases the lock by itself when the page goes away, however that happens.
const LOCK_PREFIX = "powerkettle-recording-";

export class Journal {
  #store; // the store, or a promise of it; see openStore()
  #onError;
  #locks; // navigator.locks, or null (then every recording in the journal is offered)
  #unlock = null; // releases the lock of the recording being written
  // The recording being written: its record {id, startedMs, updatedMs, size, saved, name}, the
  // pieces handed over and not stored yet, and the time of the latest flush asked for.
  #open = null;
  #cut = new Set(); // ids of recordings whose copy ended early, at a write that failed
  #chain = Promise.resolve(); // storage operations run one at a time, in the order asked for

  constructor(store, onError = () => {}, locks = null) {
    this.#store = store;
    this.#onError = onError;
    this.#locks = locks;
    Promise.resolve(store).catch(() => {}); // an unavailable storage is reported by the first use
  }

  /** Runs one storage operation after the earlier ones. Resolves to its result, or to `fallback`. */
  #run(operation, fallback) {
    const result = this.#chain.then(async () => operation(await this.#store)).catch((err) => {
      this.#onError(err);
      return fallback;
    });
    this.#chain = result.then(() => {});
    return result;
  }

  /**
   * A new recording starts. Recordings a save was started for are let go now; one that was never
   * saved stays until the owner saves or discards it.
   */
  begin(startedMs) {
    const session = { id: startedMs, startedMs, updatedMs: startedMs, size: 0, saved: false, name: null };
    this.#open = { session, pending: [], nowMs: startedMs };
    this.end();
    if (this.#locks) {
      const held = new Promise((release) => { this.#unlock = release; });
      Promise.resolve(this.#locks.request(LOCK_PREFIX + session.id, () => held)).catch(this.#onError);
    }
    return this.#run(async (store) => {
      for (const old of await store.sessions()) if (old.saved) await store.remove(old.id);
      await store.put({ ...session });
    });
  }

  /** The recording is complete (stopped): nothing more will be written to it. */
  end() {
    this.#unlock?.();
    this.#unlock = null;
  }

  /** Hands over new pieces (Uint8Arrays of whole records). They are written by the next flush. */
  add(pieces) {
    this.#open?.pending.push(...pieces);
  }

  /**
   * Writes what was handed over and is not stored yet, as one stored piece. If a write fails, the
   * copy of this recording ends there: what is stored is always the file up to some record, never
   * a file with a hole in it. (The next recording gets its copy again.)
   */
  flush(nowMs) {
    const open = this.#open; // this recording's own: begin() starts a new one
    if (!open || open.pending.length === 0) return this.#chain;
    open.nowMs = nowMs;
    const { session, pending } = open;
    return this.#run(async (store) => {
      const pieces = pending.splice(0); // taken when the write runs, so writes cannot overtake each other
      const length = pieces.reduce((n, p) => n + p.length, 0);
      if (length === 0) return;
      const joined = new Uint8Array(length);
      let pos = 0;
      for (const p of pieces) {
        joined.set(p, pos);
        pos += p.length;
      }
      const size = session.size + length;
      try {
        await store.append({ ...session, size, updatedMs: open.nowMs }, joined);
      } catch (err) {
        pending.length = 0;
        this.#cut.add(session.id);
        if (this.#open === open) this.#open = null;
        throw err;
      }
      session.size = size; // only now: a write that failed is not counted
      session.updatedMs = open.nowMs;
    });
  }

  /**
   * A save (download or share) of this recording was started under `name`. A copy that ended early
   * is not the file that was saved, so it stays "not saved" and is offered as such.
   */
  markSaved(id, name) {
    if (this.#cut.has(id)) return this.#chain;
    if (this.#open?.session.id === id) Object.assign(this.#open.session, { saved: true, name });
    return this.#run(async (store) => {
      const found = (await store.sessions()).find((s) => s.id === id);
      if (found) await store.put({ ...found, saved: true, name });
    });
  }

  /**
   * The recordings in the journal, oldest first, for the page to offer after loading. Left out:
   * those still being written (by another tab), and empty ones (a start that failed), which are
   * removed.
   */
  list() {
    return this.#run(async (store) => {
      const locked = new Set(((await this.#locks?.query())?.held ?? []).map((lock) => lock.name));
      const out = [];
      for (const s of await store.sessions()) {
        if (locked.has(LOCK_PREFIX + s.id)) continue;
        if (s.size === 0) await store.remove(s.id);
        else out.push(s);
      }
      return out.sort((a, b) => a.startedMs - b.startedMs);
    }, []);
  }

  /** The recording as one Uint8Array (a valid .pkraw), or null when there is none. */
  read(id) {
    return this.#run(async (store) => {
      const pieces = await store.read(id);
      if (pieces.length === 0) return null;
      const out = new Uint8Array(pieces.reduce((n, p) => n + p.length, 0));
      let pos = 0;
      for (const p of pieces) {
        out.set(p, pos);
        pos += p.length;
      }
      return out;
    }, null);
  }

  discard(id) {
    if (this.#open?.session.id === id) this.#open = null;
    return this.#run((store) => store.remove(id));
  }
}

// ---- IndexedDB ----------------------------------------------------------------------------------

const DB_NAME = "powerkettle-journal";

/**
 * Asks for the transaction to be committed now and resolves when it is. Without the explicit
 * commit the browser commits only after the page has seen every request succeed, which a page
 * that is being closed or frozen never does: its last write would be thrown away.
 */
const committed = (tx) => new Promise((resolve, reject) => {
  tx.oncomplete = () => resolve();
  tx.onabort = () => reject(tx.error ?? new Error("storage transaction aborted"));
  tx.commit?.();
});
const result = (request) => new Promise((resolve, reject) => {
  request.onsuccess = () => resolve(request.result);
  request.onerror = () => reject(request.error);
});
/** The keys of one recording's pieces: [recording id, byte offset of the piece in the file]. */
const piecesOf = (id) => IDBKeyRange.bound([id, 0], [id, Infinity]);

/**
 * Opens the store the page uses: "sessions" holds one record per recording, "chunks" its pieces,
 * each under the key [recording id, byte offset in the file], so reading a key range returns them
 * in file order. The promise rejects when the browser offers no storage.
 */
export function openStore(indexedDB = globalThis.indexedDB) {
  return new Promise((resolve, reject) => {
    if (!indexedDB) {
      reject(new Error("this browser has no IndexedDB"));
      return;
    }
    const open = indexedDB.open(DB_NAME, 1);
    open.onupgradeneeded = () => {
      open.result.createObjectStore("sessions", { keyPath: "id" });
      open.result.createObjectStore("chunks");
    };
    open.onerror = () => reject(open.error);
    open.onsuccess = () => resolve(idbStore(open.result));
  });
}

function idbStore(db) {
  return {
    put(session) {
      const tx = db.transaction("sessions", "readwrite");
      tx.objectStore("sessions").put(session);
      return committed(tx);
    },
    /**
     * `session` is the record after this piece (its size includes it). One transaction, forced to
     * disk, for the piece and the record that counts it.
     */
    append(session, bytes) {
      const tx = db.transaction(["sessions", "chunks"], "readwrite", { durability: "strict" });
      tx.objectStore("chunks").put(bytes, [session.id, session.size - bytes.length]);
      tx.objectStore("sessions").put(session);
      return committed(tx);
    },
    sessions() {
      return result(db.transaction("sessions").objectStore("sessions").getAll());
    },
    read(id) {
      return result(db.transaction("chunks").objectStore("chunks").getAll(piecesOf(id)));
    },
    remove(id) {
      const tx = db.transaction(["sessions", "chunks"], "readwrite");
      tx.objectStore("sessions").delete(id);
      tx.objectStore("chunks").delete(piecesOf(id));
      return committed(tx);
    },
  };
}
