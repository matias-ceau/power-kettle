// Web Bluetooth link to the PowerKettle. Emits (CustomEvent, detail):
//   imu            {bytes: Uint8Array (copy), phoneMs}
//   status         {bytes, phoneMs, source: "notify" | "read"}  ("read" = from readStatus())
//   connected      {reconnect: boolean}
//   restarted      {}            an automatic reconnect re-sent `start` (follows its `connected`)
//   disconnected   {willRetry: boolean}
//   reconnecting   {attempt, delayMs}
//   gaveup         {}            all reconnect attempts failed (never while streaming, see below)
// The firmware notifies without checking subscriptions, so notifications on imu_stream AND
// status are enabled (and awaited) before `start` is ever written, on every (re)connect.
// Every GATT operation (subscribe, control write, status read) goes through #gatt(), one at a
// time: Chrome on Android refuses an operation started while another is still pending.
import { SERVICE_UUID, IMU_UUID, CONTROL_UUID, STATUS_UUID, encodeCommand } from "./protocol.js";

// Waits before the reconnect attempts. With no recording running it gives up after these. While
// streaming it never gives up (the last delay repeats): nobody is at the phone to tap Connect, the
// device never sleeps, and every second not reconnected is a second not recorded.
export const RECONNECT_DELAYS_MS = Object.freeze([1000, 2000, 4000, 8000, 16000]);
const DEVICE_NAME = "PowerKettle";

const phoneNow = () => performance.timeOrigin + performance.now();
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

export class KettleBle extends EventTarget {
  #device = null;
  #control = null;
  #status = null;
  #reading = false; // a readStatus() is in flight
  #readAsked = false; // a readStatus() is waiting for its turn or in flight
  #lastStatusValue = null; // DataView of the last status event, to spot a read's own event
  #queue = Promise.resolve(); // settles when the last GATT operation asked for has finished
  #streaming = false; // a `start` was sent and no `stop` since: re-send it after a reconnect
  #stops = 0; // stops asked for so far, to notice one that arrives while a start is in flight
  #userClosed = false;
  #generation = 0; // bumped on every connect/disconnect so stale retry loops stop
  #retrying = false; // a reconnect loop is running; drops during it are its own failures
  #connecting = false; // connect() is setting up; a drop now is that connect() failing
  #delays;
  #sleep;
  #bluetooth;

  /** Options exist for tests; the page uses the defaults. */
  constructor({ delaysMs = RECONNECT_DELAYS_MS, sleepFn = sleep, bluetooth = null } = {}) {
    super();
    this.#delays = delaysMs;
    this.#sleep = sleepFn;
    this.#bluetooth = bluetooth;
  }

  get connected() {
    return !!this.#device?.gatt?.connected && this.#control !== null;
  }

  #emit(type, detail = {}) {
    this.dispatchEvent(new CustomEvent(type, { detail }));
  }

  /** Opens the chooser (needs a user gesture), connects and subscribes. */
  async connect() {
    this.#userClosed = false;
    const gen = ++this.#generation;
    const bluetooth = this.#bluetooth ?? navigator.bluetooth;
    const device = await bluetooth.requestDevice({
      filters: [{ name: DEVICE_NAME }],
      optionalServices: [SERVICE_UUID],
    });
    if (this.#device && this.#device !== device) {
      this.#device.removeEventListener("gattserverdisconnected", this.#onDrop);
    }
    this.#device = device;
    device.addEventListener("gattserverdisconnected", this.#onDrop);
    this.#connecting = true;
    try {
      await this.#setup();
    } catch (err) {
      // A half-open first connection is not worth retrying behind the user's back.
      this.#userClosed = true;
      this.#control = null;
      try { device.gatt.disconnect(); } catch { /* already down */ }
      throw err;
    } finally {
      this.#connecting = false;
    }
    if (gen === this.#generation) this.#emit("connected", { reconnect: false });
  }

  disconnect() {
    this.#userClosed = true;
    this.#streaming = false;
    this.#generation++;
    this.#control = null;
    if (!this.#device) return;
    this.#device.gatt?.disconnect();
    this.#emit("disconnected", { willRetry: false });
  }

  /**
   * Control write (with response). Tracks start/stop so a reconnect can resume streaming.
   * A stop is recorded as intent before the write, so it holds even if the link is down or
   * the write fails: a reconnect must never re-send `start` after the caller asked to stop.
   */
  async send(cmdBytes) {
    if (cmdBytes[0] === 0x02) {
      this.#streaming = false;
      this.#stops++;
    }
    const control = this.#control;
    if (!control) throw new Error("not connected");
    const stopsBefore = this.#stops;
    await this.#gatt(() => control.writeValueWithResponse(cmdBytes));
    // A stop asked for while this start was waiting or in flight is written after it and wins.
    if (cmdBytes[0] === 0x01 && this.#stops === stopsBefore) this.#streaming = true;
  }

  /**
   * Runs GATT operations one at a time, in the order they were asked for. Android accepts one
   * operation per connection at a time and refuses a second one started meanwhile ("GATT
   * operation failed for unknown reason"); desktop Chrome does not, which hides it on the bench.
   */
  #gatt(operation) {
    const result = this.#queue.then(operation);
    this.#queue = result.then(() => {}, () => {});
    return result;
  }

  async #setup() {
    const server = await this.#device.gatt.connect();
    // Start with an empty queue: an operation the previous connection never answered must not
    // hold up this one.
    this.#queue = Promise.resolve();
    const service = await server.getPrimaryService(SERVICE_UUID);
    const [imu, control, status] = await Promise.all([
      service.getCharacteristic(IMU_UUID),
      service.getCharacteristic(CONTROL_UUID),
      service.getCharacteristic(STATUS_UUID),
    ]);
    // Stable handler references: if a browser hands back the same characteristic object after a
    // reconnect, addEventListener de-duplicates instead of delivering every packet twice.
    imu.addEventListener("characteristicvaluechanged", this.#onImu);
    status.addEventListener("characteristicvaluechanged", this.#onStatus);
    await this.#gatt(() => imu.startNotifications());
    await this.#gatt(() => status.startNotifications());
    this.#status = status;
    this.#control = control;
  }

  /**
   * Reads status with a GATT read and emits it as a `status` event with source "read". Long reads
   * are not limited by the ATT MTU, so this gets all 28 bytes when notifications are truncated.
   * Browsers following the spec also fire characteristicvaluechanged for the read (with the same
   * DataView); that event is then the one emitted, so the value is emitted once either way.
   */
  async readStatus() {
    if (!this.#control) throw new Error("not connected");
    if (this.#readAsked) return;
    this.#readAsked = true;
    const status = this.#status;
    let dv;
    try {
      dv = await this.#gatt(async () => {
        this.#reading = true;
        try {
          return await status.readValue();
        } finally {
          this.#reading = false;
        }
      });
    } finally {
      this.#readAsked = false;
    }
    if (dv !== this.#lastStatusValue) this.#emitValue("status", dv, { source: "read" });
  }

  #onImu = (e) => this.#emitValue("imu", e.target.value);
  #onStatus = (e) => {
    this.#lastStatusValue = e.target.value;
    this.#emitValue("status", e.target.value, { source: this.#reading ? "read" : "notify" });
  };

  #emitValue(type, dv, extra = {}) {
    const bytes = new Uint8Array(dv.buffer.slice(dv.byteOffset, dv.byteOffset + dv.byteLength));
    this.#emit(type, { bytes, phoneMs: phoneNow(), ...extra });
  }

  #onDrop = () => {
    if (this.#userClosed || this.#retrying || this.#connecting) return;
    this.#control = null;
    const gen = ++this.#generation;
    this.#emit("disconnected", { willRetry: true });
    this.#reconnectLoop(gen);
  };

  async #reconnectLoop(gen) {
    this.#retrying = true;
    try {
      await this.#attemptReconnects(gen);
    } finally {
      this.#retrying = false;
    }
  }

  async #attemptReconnects(gen) {
    for (let i = 0; i < this.#delays.length || this.#streaming; i++) {
      const delayMs = this.#delays[Math.min(i, this.#delays.length - 1)];
      this.#emit("reconnecting", { attempt: i + 1, delayMs });
      await this.#sleep(delayMs);
      if (gen !== this.#generation) return;
      try {
        await this.#setup();
        if (gen !== this.#generation) return;
        const restart = this.#streaming;
        if (restart) {
          const control = this.#control;
          await this.#gatt(() => control.writeValueWithResponse(encodeCommand("start")));
        }
        this.#emit("connected", { reconnect: true });
        if (restart) this.#emit("restarted");
        return;
      } catch (err) {
        console.warn(`reconnect attempt ${i + 1} failed`, err);
        this.#control = null;
        try { this.#device?.gatt?.disconnect(); } catch { /* already down */ }
      }
    }
    if (gen === this.#generation) this.#emit("gaveup");
  }
}
