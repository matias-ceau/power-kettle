// Tripwire against one side of the protocol drifting unnoticed.
//
// The firmware (C++), this app (JS) and the analysis package (Python) each carry their own copy of
// the protocol constants and of the golden packets. The JS and Python copies are tied together by
// tests/fixtures/golden.pkraw, which both must reproduce. Nothing ties the C++ to either: its test
// has the golden bytes typed in by hand, and the UUIDs, device name and sizes exist three times.
// These tests read the other languages' sources as text and compare them with the JS values, so a
// change made on one side only fails here, in the test job that needs no toolchain.
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import * as protocol from "../js/protocol.js";
import { TYPE } from "../js/rawlog.js";
import { IMU_GOLDEN, STATUS_GOLDEN } from "./golden.mjs";

const repoFile = (path) => readFileSync(new URL(`../../${path}`, import.meta.url), "utf8");
const cppTest = repoFile("firmware/test/test_proto/test_main.cpp");
const protoH = repoFile("firmware/lib/proto/proto.h");
const configH = repoFile("firmware/src/config.h");
const protocolPy = repoFile("powerkettle/protocol.py");
const rawlogPy = repoFile("powerkettle/rawlog.py");
const testProtocolPy = repoFile("tests/test_protocol.py");
const bleJs = repoFile("app/js/ble.js");
const protocolKt = repoFile("android/analysis/src/main/kotlin/org/powerkettle/analysis/Protocol.kt");
const protocolTestKt = repoFile("android/analysis/src/test/kotlin/org/powerkettle/analysis/ProtocolTest.kt");
const rawlogJs = repoFile("app/js/rawlog.js");
const rawlogKt = repoFile("android/analysis/src/main/kotlin/org/powerkettle/analysis/RawLog.kt");

/** The capture groups of `pattern` in `source`. A source that was reworded fails with a hint. */
function find(source, pattern, what) {
  const m = source.match(pattern);
  assert.ok(m, `${what}: ${pattern} no longer matches its source file; update this test with it`);
  return m.slice(1);
}

/** `static const uint8_t NAME[N] = {0x.., ...};` in the C++ test, as a hex string. */
function cppByteArray(name) {
  const [size, body] = find(cppTest, new RegExp(`${name}\\[(\\d+)\\]\\s*=\\s*\\{([^}]*)\\}`), name);
  const bytes = body.split(",").map((b) => b.trim()).filter(Boolean);
  assert.equal(bytes.length, Number(size), `${name}: declared size`);
  for (const b of bytes) assert.match(b, /^0x[0-9a-fA-F]{2}$/, `${name}: element ${b}`);
  return bytes.map((b) => b.slice(2).toLowerCase()).join("");
}

const pyHex = (name) => find(testProtocolPy, new RegExp(`^${name} = bytes\\.fromhex\\("([0-9a-f]+)"\\)`, "m"), name)[0];

test("golden IMU packet is the same in the C++ test, the JS tests and the Python tests", () => {
  assert.equal(cppByteArray("kGoldenImu"), IMU_GOLDEN);
  assert.equal(pyHex("IMU_GOLDEN"), IMU_GOLDEN);
});

test("golden status packet is the same in the C++ test, the JS tests and the Python tests", () => {
  assert.equal(cppByteArray("kGoldenStatus"), STATUS_GOLDEN);
  assert.equal(pyHex("STATUS_GOLDEN"), STATUS_GOLDEN);
});

test("the four UUIDs are the same in firmware config.h, protocol.js and protocol.py", () => {
  const [head, tail] = find(configH, /#define PK_UUID\(n\) "([0-9a-f-]+)" #n "([0-9a-f-]+)"/, "PK_UUID");
  const cpp = (name) => head + find(configH, new RegExp(`${name} = PK_UUID\\((\\d)\\);`), name)[0] + tail;
  const py = (name) => find(protocolPy, new RegExp(`^${name} = "([0-9a-f-]+)"`, "m"), name)[0];
  for (const [cppName, pyName, js] of [
    ["kUuidService", "SERVICE_UUID", protocol.SERVICE_UUID],
    ["kUuidImuStream", "IMU_UUID", protocol.IMU_UUID],
    ["kUuidControl", "CONTROL_UUID", protocol.CONTROL_UUID],
    ["kUuidStatus", "STATUS_UUID", protocol.STATUS_UUID],
  ]) {
    assert.equal(cpp(cppName), js, cppName);
    assert.equal(py(pyName), js, pyName);
  }
});

test("the advertised device name is the one the chooser filters on", () => {
  const [firmware] = find(configH, /kDeviceName = "([^"]+)";/, "kDeviceName");
  const [app] = find(bleJs, /const DEVICE_NAME = "([^"]+)";/, "DEVICE_NAME");
  assert.equal(app, firmware);
});

test("packet sizes and the status version are the same in proto.h, protocol.js and protocol.py", () => {
  const cpp = (name) => Number(find(protoH, new RegExp(`constexpr size_t ${name} = (\\d+);`), name)[0]);
  const py = (name) => Number(find(protocolPy, new RegExp(`^${name} = (\\d+)\\b`, "m"), name)[0]);
  // Size of a little-endian struct format such as "<BBHHBBHhIIQ".
  const pyStruct = (name) => {
    const [format] = find(protocolPy, new RegExp(`^${name} = struct\\.Struct\\("<([A-Za-z]+)"\\)`, "m"), name);
    const width = { B: 1, b: 1, H: 2, h: 2, I: 4, i: 4, Q: 8, q: 8 };
    return [...format].reduce((n, c) => n + (width[c] ?? assert.fail(`${name}: unknown format ${c}`)), 0);
  };
  assert.equal(cpp("kMaxSamples"), protocol.MAX_SAMPLES_PER_PACKET);
  assert.equal(py("MAX_SAMPLES_PER_PACKET"), protocol.MAX_SAMPLES_PER_PACKET);
  assert.equal(cpp("kImuHeader"), protocol.IMU_HEADER_BYTES);
  assert.equal(pyStruct("_IMU_HEADER"), protocol.IMU_HEADER_BYTES);
  assert.equal(cpp("kSampleBytes"), protocol.IMU_SAMPLE_BYTES);
  assert.equal(py("_IMU_SAMPLE_BYTES"), protocol.IMU_SAMPLE_BYTES);
  assert.equal(cpp("kStatusLen"), protocol.STATUS_BYTES);
  assert.equal(pyStruct("_STATUS"), protocol.STATUS_BYTES);
  assert.equal(Number(find(protoH, /out\[0\] = (\d+);\s*\/\/ version/, "status version byte")[0]), protocol.STATUS_VERSION);
  assert.equal(py("STATUS_VERSION"), protocol.STATUS_VERSION);
});

test("command opcodes are the same in proto.h and protocol.js", () => {
  const [body] = find(protoH, /enum class Op : uint8_t \{([^}]*)\}/, "enum Op");
  const op = Object.fromEntries([...body.matchAll(/(\w+) = (\d+)/g)].map((m) => [m[1], Number(m[2])]));
  assert.equal(protocol.encodeCommand("start")[0], op.Start);
  assert.equal(protocol.encodeCommand("stop")[0], op.Stop);
  assert.equal(protocol.encodeCommand("ping")[0], op.Ping);
  assert.equal(protocol.encodeCommand("set_config", { odrHz: 400, accRangeG: 16, gyroRangeDps: 2000 })[0], op.SetConfig);
});

test("record type numbers are the same in rawlog.js and rawlog.py", () => {
  const ids = find(rawlogPy, /^REC_IMU, REC_STATUS, REC_MARKER, REC_EVENT = (\d+), (\d+), (\d+), (\d+)$/m, "REC_*");
  assert.deepEqual(ids.map(Number), [TYPE.IMU, TYPE.STATUS, TYPE.MARKER, TYPE.EVENT]);
});

test("the Kotlin .pkraw port has the same magic and record type numbers", () => {
  const [js] = find(rawlogJs, /^const MAGIC = new TextEncoder\(\)\.encode\("([^"]*)"\);/m, "rawlog.js MAGIC");
  const [py] = find(rawlogPy, /^MAGIC = b"([^"]*)"/m, "rawlog.py MAGIC");
  const [kt] = find(rawlogKt, /^val MAGIC: ByteArray = "([^"]*)"\.toByteArray\(Charsets\.US_ASCII\)/m, "RawLog.kt MAGIC");
  assert.equal(py, js);
  assert.equal(kt, js);
  const ktRec = (name) => Number(find(rawlogKt, new RegExp(`^const val ${name} = (\\d+)$`, "m"), name)[0]);
  assert.deepEqual(
    ["REC_IMU", "REC_STATUS", "REC_MARKER", "REC_EVENT"].map(ktRec),
    [TYPE.IMU, TYPE.STATUS, TYPE.MARKER, TYPE.EVENT],
  );
});

test("the Kotlin protocol port has the same UUIDs, constants and golden packets", () => {
  const kt = (name) => find(protocolKt, new RegExp(`^(?:private )?const val ${name} = "?([0-9a-f-]+)"?\\s*(?://.*)?$`, "m"), name)[0];
  for (const [name, js] of [
    ["SERVICE_UUID", protocol.SERVICE_UUID],
    ["IMU_UUID", protocol.IMU_UUID],
    ["CONTROL_UUID", protocol.CONTROL_UUID],
    ["STATUS_UUID", protocol.STATUS_UUID],
  ]) {
    assert.equal(kt(name), js, name);
  }
  assert.equal(Number(kt("MAX_SAMPLES_PER_PACKET")), protocol.MAX_SAMPLES_PER_PACKET);
  assert.equal(Number(kt("STATUS_VERSION")), protocol.STATUS_VERSION);
  assert.equal(Number(kt("IMU_HEADER_BYTES")), protocol.IMU_HEADER_BYTES);
  assert.equal(Number(kt("IMU_SAMPLE_BYTES")), protocol.IMU_SAMPLE_BYTES);
  assert.equal(Number(kt("STATUS_BYTES")), protocol.STATUS_BYTES);
  const ktList = (name) => find(protocolKt, new RegExp(`^val ${name}: List<Int> = listOf\\(([^)]*)\\)`, "m"), name)[0]
    .split(",").map((v) => Number(v.trim()));
  assert.deepEqual(ktList("VALID_ODR_HZ"), protocol.VALID_ODR_HZ);
  assert.deepEqual(ktList("VALID_ACC_RANGE_G"), protocol.VALID_ACC_RANGE_G);
  assert.deepEqual(ktList("VALID_GYRO_RANGE_DPS"), protocol.VALID_GYRO_RANGE_DPS);
  const ktHex = (name) => find(protocolTestKt, new RegExp(`^private val ${name} = hex\\("([0-9a-f]+)"\\)`, "m"), name)[0];
  assert.equal(ktHex("IMU_GOLDEN"), IMU_GOLDEN);
  assert.equal(ktHex("STATUS_GOLDEN"), STATUS_GOLDEN);
});
