// Injected with page.addInitScript(): a stand-in for navigator.bluetooth that behaves like a
// PowerKettle (firmware/src/main.cpp + ble_link.cpp) seen through Chrome's Web Bluetooth.
// Options come from window.__pkOpts (set by an earlier init script).
//   androidBusy   model Android's BluetoothGatt: one GATT operation at a time per connection; a second
//                 read / write / CCCD write started while one is pending fails at once with
//                 "GATT operation failed for unknown reason." (Chromium kFailed -> NotSupportedError)
//   opDelayMs     round-trip time of one GATT operation
//   mtu           negotiated ATT MTU (status notifications are cut to mtu - 3 bytes)
//   hasService    false: the chosen device has no PowerKettle service (wrong device / firmware)
//   statusVersion version byte of the status payload
//   connectFails  number of gatt.connect() calls that fail first
(() => {
  const SVC = "f3a10001-6c1e-4b8e-9d2a-5e7c0b4a1d00";
  const IMU = "f3a10002-6c1e-4b8e-9d2a-5e7c0b4a1d00";
  const CTL = "f3a10003-6c1e-4b8e-9d2a-5e7c0b4a1d00";
  const STA = "f3a10004-6c1e-4b8e-9d2a-5e7c0b4a1d00";
  const o = Object.assign({
    androidBusy: false, opDelayMs: 20, mtu: 247, hasService: true, statusVersion: 1, connectFails: 0,
    connectDelayMs: 200, rateHz: 400, batteryMv: 3987, chooser: "ok", // ok | cancel | noadapter
  }, window.__pkOpts || {});
  const log = [];
  const note = (s) => log.push(s);
  const err = (name, msg) => new DOMException(msg, name);
  const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

  // ---- link + GATT ---------------------------------------------------------------------------
  let linkUp = false;      // radio link
  let epoch = 0;           // bumps on every disconnect: attribute objects of older epochs are dead
  let busy = false;        // Android mDeviceBusy
  let chars = null;        // characteristic objects of the current connection
  const stats = { overlaps: 0, ops: 0 };

  async function gattOp(name, epochAtCall, fn) {
    stats.ops++;
    if (epochAtCall !== epoch || !linkUp) throw err("NetworkError", "GATT Server is disconnected. Cannot perform GATT operations. (Re)connect first with `device.gatt.connect`.");
    if (busy) {
      stats.overlaps++;
      note(`overlap:${name}`);
      if (o.androidBusy) throw err("NotSupportedError", "GATT operation failed for unknown reason.");
    }
    busy = true;
    try {
      await sleep(o.opDelayMs);
      if (epochAtCall !== epoch || !linkUp) throw err("NetworkError", "GATT Server is disconnected. Cannot perform GATT operations. (Re)connect first with `device.gatt.connect`.");
      return fn();
    } finally {
      busy = false;
    }
  }

  function makeChar(uuid, e) {
    const c = new EventTarget();
    c.uuid = uuid;
    c.value = null;
    c.notifying = false;
    c.startNotifications = () => gattOp(`notify:${uuid.slice(4, 8)}`, e, () => { c.notifying = true; note(`notify:${uuid.slice(4, 8)}`); return c; });
    c.writeValueWithResponse = (b) => {
      const bytes = new Uint8Array(b.buffer ? b.buffer.slice(b.byteOffset, b.byteOffset + b.byteLength) : b);
      return gattOp(`write:${uuid.slice(4, 8)}`, e, () => { note(`write:${[...bytes].map((x) => x.toString(16).padStart(2, "0")).join("")}`); fw.onWrite(bytes); });
    };
    c.readValue = () => gattOp(`read:${uuid.slice(4, 8)}`, e, () => {
      note(`read:${uuid.slice(4, 8)}`);
      c.value = new DataView(fw.statusBytes().buffer);
      c.dispatchEvent(new Event("characteristicvaluechanged")); // Chrome fires this for reads too
      return c.value;
    });
    return c;
  }

  const device = new EventTarget();
  device.name = "PowerKettle";
  device.id = "fake-device-id";
  device.gatt = {
    device,
    get connected() { return linkUp && this._connected; },
    _connected: false,
    async connect() {
      note("connect");
      await sleep(o.connectDelayMs);
      if (o.connectFails > 0) { o.connectFails--; throw err("NetworkError", "Connection attempt failed."); }
      if (!fw.powered) throw err("NetworkError", "Bluetooth Device is no longer in range.");
      linkUp = true;
      this._connected = true;
      const e = epoch;
      chars = { [IMU]: makeChar(IMU, e), [CTL]: makeChar(CTL, e), [STA]: makeChar(STA, e) };
      fw.onConnect();
      return this;
    },
    disconnect() {
      if (!this._connected) return;
      note("disconnect()");
      dropLink();
    },
    async getPrimaryService(u) {
      if (!this.connected) throw err("NetworkError", "GATT Server is disconnected. Cannot retrieve services. (Re)connect first with `device.gatt.connect`.");
      if (!o.hasService || u !== SVC) throw err("NotFoundError", `No Services matching UUID ${u} found in Device.`);
      const e = epoch;
      return {
        uuid: SVC,
        async getCharacteristic(cu) {
          if (e !== epoch) throw err("InvalidStateError", "Service is no longer valid. Remember to retrieve the service again after reconnecting.");
          if (!chars[cu]) throw err("NotFoundError", `No Characteristics matching UUID ${cu} found in Service with UUID ${SVC}.`);
          return chars[cu];
        },
      };
    },
  };

  function dropLink() {
    if (!linkUp && !device.gatt._connected) return;
    linkUp = false;
    device.gatt._connected = false;
    epoch++;
    busy = false;
    fw.onDisconnect();
    device.dispatchEvent(new Event("gattserverdisconnected"));
  }

  // ---- firmware model ------------------------------------------------------------------------
  const maxSamplesForMtu = (mtu) => (mtu < 23 ? 0 : Math.min(19, Math.floor((mtu - 3 - 8) / 12)));
  const fw = {
    powered: true, imuOk: true,
    streaming: false, seq: 0, sampleIndex: 0, dropped: 0, timeUs: 0n, sent: 0, lastSendMs: 0, bootMs: performance.now(),
    notify(uuid, bytes) {
      const c = chars && chars[uuid];
      if (!linkUp || !c || !c.notifying) return; // Chrome delivers only with an active notify session
      c.value = new DataView(bytes.buffer);
      c.dispatchEvent(new Event("characteristicvaluechanged"));
    },
    statusBytes() {
      const b = new Uint8Array(28);
      const dv = new DataView(b.buffer);
      dv.setUint8(0, o.statusVersion);
      dv.setUint8(1, (this.streaming ? 1 : 0) | (o.batteryMv < 3500 ? 2 : 0));
      dv.setUint16(2, o.batteryMv, true);
      dv.setUint16(4, 400, true);
      dv.setUint8(6, 16);
      dv.setUint16(8, 2000, true);
      dv.setInt16(10, 0, true);
      dv.setUint32(12, this.dropped, true);
      dv.setUint32(16, this.sampleIndex, true);
      dv.setBigUint64(20, this.timeUs, true);
      return b;
    },
    sendStatus() {
      const full = this.statusBytes();
      const n = Math.min(full.length, o.mtu - 3);
      this.notify(STA, full.slice(0, n));
    },
    onConnect() {},
    onDisconnect() { this.streaming = false; },
    onWrite(b) {
      if (b.length === 1 && b[0] === 1) {
        if (this.imuOk) {
          this.streaming = true; this.seq = 0; this.sampleIndex = 0; this.sent = 0; this.dropped = 0; this.timeUs = 0n;
          this.lastSendMs = performance.now(); this.acc = 0;
        }
      } else if (b.length === 1 && b[0] === 2) {
        this.streaming = false;
      }
      setTimeout(() => this.sendStatus(), 3); // status follows every command (after the write response)
    },
    tick(dtMs) {
      if (!this.powered) return;
      // sensorDead: the sensor gives nothing; the box stays connected and its status says streaming.
      // When it comes back, the frames of the outage are skipped (index jump), like the firmware does.
      if (this.streaming && linkUp && this.sensorDead) { this.deadMs = (this.deadMs || 0) + dtMs; return; }
      if (this.streaming && linkUp && this.deadMs) {
        const lost = Math.round((o.rateHz * this.deadMs) / 1000);
        this.sampleIndex += lost; this.sent += lost; this.dropped += lost; this.deadMs = 0;
      }
      if (this.streaming && linkUp) {
        this.acc += (o.rateHz * dtMs) / 1000;
        const produced = Math.floor(this.acc);
        this.acc -= produced;
        this.sampleIndex += produced;
        if (produced > 0) this.timeUs = BigInt(Math.round((performance.now() - this.bootMs) * 1000));
        const maxN = maxSamplesForMtu(o.mtu);
        let guard = 0;
        while (this.sent < this.sampleIndex && guard++ < 64) {
          const avail = this.sampleIndex - this.sent;
          if (avail < maxN && performance.now() - this.lastSendMs < 50) break;
          const n = Math.min(avail, maxN);
          const p = new Uint8Array(8 + 12 * n);
          const dv = new DataView(p.buffer);
          dv.setUint16(0, this.seq & 0xffff, true);
          dv.setUint32(2, this.sent, true);
          dv.setUint8(6, n);
          dv.setUint8(7, 0);
          for (let i = 0; i < n; i++) dv.setInt16(8 + 12 * i + 4, 2048, true); // az = +1 g
          this.notify(IMU, p);
          this.seq++; this.sent += n; this.lastSendMs = performance.now();
        }
      }
    },
  };
  const TICK_MS = 25;
  let timersStarted = false;
  function startTimers() { // lazily, so they run on Playwright's fake clock when one is installed
    if (timersStarted) return;
    timersStarted = true;
    setInterval(() => fw.tick(TICK_MS), TICK_MS);
    setInterval(() => { if (fw.powered) fw.sendStatus(); }, 1000);
  }

  const bluetooth = {
    async requestDevice(options) {
      note(`requestDevice:${JSON.stringify(options)}`);
      startTimers();
      await sleep(50);
      if (o.chooser === "cancel") throw err("NotFoundError", "User cancelled the requestDevice() chooser.");
      if (o.chooser === "noadapter") throw err("NotFoundError", "Bluetooth adapter not available.");
      return device;
    },
    async getAvailability() { return true; },
  };
  Object.defineProperty(navigator, "bluetooth", { value: bluetooth, configurable: true });

  window.__pk = {
    o, log, stats, fw, device,
    drop: dropLink,
    powerOff() { fw.powered = false; dropLink(); },
    powerOn() { fw.powered = true; },
    get busy() { return busy; },
  };
})();
