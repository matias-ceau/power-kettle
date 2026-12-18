# Box Buffer and `resume` Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** The box keeps sampling through a Bluetooth drop, holds about 9 minutes of samples in RAM and flash, and sends the backlog in order when the phone asks with `resume`; a simulated box on the JVM behaves the same way for the app's tests.

**Architecture:** All buffer and stream decisions live in two header-only C++ classes in `firmware/lib/proto` that compile on the desktop: `SampleStore` (RAM ring, flash ring, send cursor) and `BoxCore` (run state, commands, packets). `main.cpp` becomes glue around them (sensor, Bluetooth, timers, the real flash partition). The same two classes are ported to Kotlin in a new `:box` module and wrapped by `SimBox` (virtual time, a GATT-like surface, link faults). A trace of several hundred operations, produced by the C++ classes and committed, is replayed by the Kotlin port, so the two cannot drift apart.

**Tech Stack:** C++17 header-only library + Unity tests (`pio test -e native`), Arduino-ESP32 / NimBLE-Arduino 2.5.1 on ESP32-C3 (`pio run -e c3`), `esp_partition` API; Kotlin 2.0.21 / JDK 17 / JUnit 5 in `android/` (Gradle wrapper).

**Spec:** `docs/superpowers/specs/2026-12-13-android-app-design.md` (§5 "The box: keep sampling through a drop", §8 item 2). Rulings already made are in `docs/superpowers/decisions/2026-10-14-m1-m2-rulings.md`.

## Global Constraints

- Box: ESP32-C3 SuperMini, 4 MB flash, 400 KB SRAM, single core; BMI160 at 400 Hz, 12 bytes per sample; the sensor FIFO holds about 200 ms (85 frames).
- The box is not built: nothing here runs on hardware. Everything is proven by desktop tests; hardware checks are written steps for the lifter (Task 9).
- **Nothing existing changes on the wire.** The IMU packet (`u16 seq, u32 first_index, u8 n, u8 flags, n × i16[6]`), the 28-byte status (version 1) and the commands `start` (0x01), `stop` (0x02), `set_config` (0x03), `ping` (0x04) keep their bytes and meaning. New: command `resume` (0x05) and one new characteristic.
- The web record page (`app/`) is not edited and keeps working: it sends `start` on reconnect and gets a new run from index 0.
- The Python package (`powerkettle/`, `tests/*.py`) is a frozen reference: not edited. The `.pkraw` format does not change.
- `start`: new run from index 0, buffers cleared. `stop`: ends the stream, buffers cleared.
- Flash is written only when the unsent samples and the last 10 s of sent ones no longer fit in RAM together (a drop of more than about 10 s, or such a backlog still being sent). With less backlog the stream never touches flash.
- Capacity: at least 8 minutes of unsent samples in total. Sent samples stay available for `resume` for at least 10 s, also through a drop: they go to flash with the unsent ones (packets in the air when the link breaks were sent but never arrived, and the phone asks for them again).
- Loss is never silent: every lost sample is counted in the status `dropped` field and shows as a jump in `first_index`. A sent sample the box no longer holds is counted when a `resume` asks for it.
- The flash ring is invalid at boot (nothing is recovered from it after a restart).
- Sizes on the box (decided here): RAM ring 8000 samples (20 s, 96 KB), 16 index runs, flash ring 672 sectors of 4096 bytes holding 340 samples each (671 closed sectors at most: 228,140 samples, 9.5 min), history 4000 samples (10 s, and always less than the RAM ring), abandon a stream that has waited 30 minutes for `resume` or `start`.
- Commands to verify: `cd firmware && pio test -e native`, `cd firmware && pio run -e c3`, `cd android && ./gradlew :analysis:test :box:test`. All three work in this container.

## Design decisions (read before any task)

**New characteristic instead of a new status version.** Every existing reader (web page, Python, Kotlin) rejects a status that is not 28 bytes, version 1. So the status is left alone and the new facts go in a new characteristic, `buffer`:

- UUID `f3a10005-6c1e-4b8e-9d2a-5e7c0b4a1d00`, read + notify, 16 bytes, little-endian:

| Offset | Type | Field |
|---|---|---|
| 0 | u8 | version = 1 |
| 1 | u8 | flags: bit0 `waiting` (a stream is running, the link was lost, nothing is sent until `resume` or `start`); bit1 `flash` (the flash ring holds samples) |
| 2 | u16 | reserved, 0 |
| 4 | u32 | `run_id`: 0 when no run since boot; a random non-zero value chosen at each `start` |
| 8 | u32 | `oldest_index`: index of the oldest sample held (the next sample index when nothing is held) |
| 12 | u32 | `backlog`: samples held and not yet sent (0 when not streaming) |

  It is notified together with every status (once a second and after every command).
- Command `resume`: `0x05` followed by `u32 next_index` (5 bytes). Any other length is invalid.

**Stream rules** (`BoxCore`):

- On link loss during a stream the box keeps sampling with the same indices and becomes `waiting`: it sends nothing until `resume` or `start`. (Packets in the air at the drop are lost; only the phone knows what it has.) A stream is sent only to the connection whose `start` or `resume` was applied; a command written on a connection that has ended is dropped.
- `resume(i)` while streaming: the send cursor becomes `i`, limited to the next sample index; sending restarts from the first held sample at or after it. Sent samples at or after `i` that are no longer held are counted in `dropped` then. While not streaming it changes nothing (the status and buffer notifications that follow every command tell the phone to send `start`).
- The cursor is a **sample index**, not a buffer position. "Sent" means `index < cursor`.
- `seq` counts packets sent in the run (u16, wraps); it does not restart at `resume`.
- IMU `flags` bit0 is set on the first packet after any loss, as today.

**Store rules** (`SampleStore`): the held samples are one log in index order: closed flash sectors (oldest), the staging sector (in RAM, not yet written), the RAM ring (newest).

- A flash sector holds one run of consecutive indices, at most `C` samples; a directory in RAM gives each sector's first index and count. Nothing but samples is written to flash.
- `push` first makes room, then stores the sample. Room for the index run: while the sample does not continue the newest run and all `K` runs are in use, the ring's oldest sample is removed (so the oldest run goes, whole). Room for the sample: if the ring is then full, its oldest sample is removed. Each removed sample `e` is handled the same way:
  1. `e` is sent and the ring still holds at least `history` sent samples without it: `e` is discarded, and with it the whole flash log if one is active (it then holds only older sent samples);
  2. otherwise `e` goes to staging, sent or not (the flash log becomes active). So the last `history` sent samples are kept through a drop, in flash once the ring has no room for them.
- Staging takes `e` if it is empty or `e` continues its run and it has room; otherwise it is flushed first. It is also flushed as soon as it is full.
- Flush: erase the write sector unless it was erased ahead, write the staged samples, record the directory entry. If the ring then holds `S` sectors, the oldest sector is forgotten and its unsent samples are counted lost. If erase or write fails, the staged unsent samples are counted lost. Staging is empty afterwards in every case.
- Sent samples that are given up (discarded by rule 1 with the flash log, in a forgotten or failed sector, or pushed out with no flash device) are not counted then. The store remembers them as up to `K` runs of indices (touching runs are joined; with more, the run with the lowest indices is forgotten). `seek(i)` counts the remembered samples at or after `i` as lost and forgets them, so each is counted once.
- `service()` erases the write sector ahead when the flash log is active and it is not erased yet; at most one erase per call.
- Forgetting the flash log keeps the write position (wear goes round the ring) and whether that sector is erased.
- With no flash device (null), an unsent sample pushed out of RAM is counted lost at once, and a sent one is remembered as given up.
- A pushed sample is always stored. (Sent samples stay in the ring as history, so runs are freed only by removing samples: refusing the new sample instead would refuse every later one too.)
- `peek` returns consecutive samples from one part of the log (one flash sector, the staging sector, or one index run of the ring), with one exception: a run that continues from the staging sector into the ring is read across that boundary, up to `max`. (While the ring is full of unsent samples every new sample moves the ring's oldest into staging; a reader held at the staging boundary would only ever get what was staged since its last packet, and would never reach the ring.)
- A flash read failure in `peek` counts that sector's unsent samples lost and moves the cursor past the sector.

**Parity between firmware and simulator.** The C++ test program generates a trace (operations and their results), which is committed as `firmware/test/test_core/box_trace.inc`. The C++ test regenerates it and compares; the Kotlin test replays every operation against the Kotlin port and compares the same lines.

## Review Focus

1. The phone asks `resume` for an index the box no longer holds, or one it has not produced yet (out of step after a long drop or a box restart): the box sends from the oldest sample it holds, or waits for new samples; it never sends out of order. Tests: Task 2 `test_store_seek_before_oldest_and_past_newest`, Task 4 `test_core_resume_clamps`, Task 8 `twelveMinuteDropShowsOneExplicitGap`.
2. Flash trouble: the box was not reflashed with the new partition table, or an erase, write or read fails. The box works from RAM, counts what it loses, and the stream never stalls. Tests: Task 3 `test_store_flash_failures_are_counted`, Task 2 `test_store_without_flash_counts_unsent_overflow`; Task 6 boot log line.
3. Reconnect storms: the link drops again during catch-up, `resume` arrives twice, the web page sends `start` while the box is waiting. Order is kept, nothing before the asked index is sent, flash is not rewritten needlessly. Tests: Task 4 `test_core_link_lost_twice_and_double_resume`, Task 8 `repeatedDropsDuringCatchUp`, `startWhileWaitingBeginsNewRun`.
4. Bursts of sensor loss while buffering (many gaps): index runs or sectors run out. Losses are counted and explicit, the store stays consistent. Tests: Task 2 `test_store_runs_exhausted`, `test_store_recovers_after_many_gaps`, Task 3 `test_store_runs_exhausted_spills_run_to_flash`, `test_store_gap_closes_sector_early`.
5. A client that never comes back (app crashed, phone off), or that reconnects and says nothing, while the box streams: the flash must not be written forever and the box must accept a new `start`. Tests: Task 8 `abandonedStreamStops`, `silentClientDoesNotKeepAStreamAlive`; Task 6 loop rule.

---

### Task 1: Wire additions: `resume` and the `buffer` characteristic

**Files:**
- Modify: `firmware/lib/proto/proto.h`, `firmware/test/test_proto/test_main.cpp`
- Modify: `android/analysis/src/main/kotlin/org/powerkettle/analysis/Protocol.kt`, `android/analysis/src/test/kotlin/org/powerkettle/analysis/ProtocolTest.kt`
- Create: `docs/hardware/ble-protocol.md`

**Interfaces:**
- Produces (C++, namespace `pk`): `constexpr size_t kBufferLen = 16;` `struct BufferFields { uint8_t flags; uint32_t run_id, oldest_index, backlog; };` `size_t encode_buffer(uint8_t* out, const BufferFields& f);` `Op::Resume = 5`; `Command` gains `uint32_t next_index` (0 for other ops).
- Produces (Kotlin, `org.powerkettle.analysis`): `const val BUFFER_UUID`; `data class BufferState(val version: Int, val flags: Int, val runId: Long, val oldestIndex: Long, val backlog: Long)` with `val waiting: Boolean`, `val flashActive: Boolean`; `fun decodeBufferState(b: ByteArray): BufferState`; `Command.Resume(val nextIndex: Long)` handled by `encodeCommand`.

- [ ] **Step 1: Write the failing C++ tests** in `test_main.cpp` (and add them to `main`):

```cpp
static const uint8_t kGoldenBuffer[16] = {0x01, 0x03, 0x00, 0x00, 0x78, 0x56, 0x34, 0x12,
                                          0xe8, 0x03, 0x00, 0x00, 0x70, 0x11, 0x01, 0x00};

void test_encode_buffer_golden() {
  BufferFields f{};
  f.flags = 3;
  f.run_id = 0x12345678;
  f.oldest_index = 1000;
  f.backlog = 70000;
  uint8_t out[24];
  std::memset(out, 0xAA, sizeof(out));
  TEST_ASSERT_EQUAL_UINT32(16, encode_buffer(out, f));
  TEST_ASSERT_EQUAL_UINT8_ARRAY(kGoldenBuffer, out, 16);
  TEST_ASSERT_EQUAL_UINT8(0xAA, out[16]);
}

void test_parse_resume() {
  const uint8_t b[] = {0x05, 0xe8, 0x03, 0x00, 0x00};
  Command c = parse_command(b, sizeof(b));
  TEST_ASSERT_TRUE(c.op == Op::Resume);
  TEST_ASSERT_EQUAL_UINT32(1000, c.next_index);
  const uint8_t max[] = {0x05, 0xff, 0xff, 0xff, 0xff};
  TEST_ASSERT_EQUAL_UINT32(0xFFFFFFFFu, parse_command(max, 5).next_index);
  TEST_ASSERT_TRUE(parse_command(b, 4).op == Op::Invalid);
  const uint8_t six[] = {0x05, 0, 0, 0, 0, 0};
  TEST_ASSERT_TRUE(parse_command(six, 6).op == Op::Invalid);
  const uint8_t start[] = {0x01};
  TEST_ASSERT_EQUAL_UINT32(0, parse_command(start, 1).next_index);
}
```

- [ ] **Step 2:** Run `cd firmware && pio test -e native -f test_proto`. Expected: does not compile (`BufferFields`, `Op::Resume` unknown).
- [ ] **Step 3:** Implement in `proto.h` (add `detail::get_u32`). Run again. Expected: 18 test cases pass.
- [ ] **Step 4: Write the failing Kotlin tests** in `ProtocolTest.kt`:

```kotlin
private val goldenBuffer = byteArrayOf(0x01, 0x03, 0, 0, 0x78, 0x56, 0x34, 0x12, 0xe8.toByte(), 0x03, 0, 0, 0x70, 0x11, 0x01, 0)

@Test fun decodeBufferStateGolden() {
    val s = decodeBufferState(goldenBuffer)
    assertEquals(BufferState(version = 1, flags = 3, runId = 0x12345678, oldestIndex = 1000, backlog = 70000), s)
    assertTrue(s.waiting); assertTrue(s.flashActive)
    assertEquals(0xFFFFFFFFL, decodeBufferState(goldenBuffer.copyOf().also { for (i in 4..7) it[i] = -1 }).runId)
}
@Test fun decodeBufferStateRejectsWrongLengthAndVersion() {
    assertFailsWith<IllegalArgumentException> { decodeBufferState(goldenBuffer.copyOf(15)) }
    assertFailsWith<IllegalArgumentException> { decodeBufferState(goldenBuffer.copyOf().also { it[0] = 2 }) }
}
@Test fun encodeResume() {
    assertContentEquals(byteArrayOf(0x05, 0xe8.toByte(), 0x03, 0, 0), encodeCommand(Command.Resume(1000)))
    assertContentEquals(byteArrayOf(0x05, -1, -1, -1, -1), encodeCommand(Command.Resume(0xFFFFFFFFL)))
    assertFailsWith<IllegalArgumentException> { encodeCommand(Command.Resume(-1)) }
    assertFailsWith<IllegalArgumentException> { encodeCommand(Command.Resume(0x100000000L)) }
}
```

- [ ] **Step 5:** Run `cd android && ./gradlew :analysis:test --tests '*ProtocolTest*'`. Expected: compile error. Implement in `Protocol.kt` (`BUFFER_UUID = "f3a10005-6c1e-4b8e-9d2a-5e7c0b4a1d00"`). Run again. Expected: PASS.
- [ ] **Step 6:** Write `docs/hardware/ble-protocol.md`: the service and its four characteristics with UUIDs, the IMU packet, the status (28 bytes, from `proto.h`), the buffer table above, the five commands with their bytes, and the reconnect sequence for a client that keeps a run alive: connect, subscribe, read status and buffer; if the status says streaming and `run_id` is the client's own, send `resume(next index it needs)`, otherwise read the buffer, send `start` and take as the new `run_id` the first buffer value that differs from the one read (a notification made just before the box applied `start` can arrive after the write). The rules a client follows after `resume` (which packet is the answer, a gap that cannot be filled, writing `resume` again, what is never written to the file) are part of this document. One paragraph each on what `waiting`, `oldest_index` and `backlog` mean for the client, and one on speed: the client asks for ATT MTU 247 and a high connection priority, and can heal a jump in `first_index` while connected by sending `resume` (the box keeps at least 10 s of sent samples).
- [ ] **Step 7: Commit** (`proto: resume command and buffer characteristic`).

### Task 2: `SampleStore`, RAM tier

**Files:**
- Modify: `firmware/lib/proto/ring_buffer.h`, `firmware/lib/proto/segments.h`, `firmware/test/test_proto/test_main.cpp`
- Create: `firmware/lib/proto/sample_store.h`, `firmware/lib/proto/fake_flash.h`, `firmware/test/test_store/test_main.cpp`

**Interfaces:**
- Produces: `RingBuffer<N>::peek_at(size_t offset, Sample* out, size_t max) const -> size_t` (copies from `offset` samples after the front); `Segments<K>::size() const`, `first(size_t i) const -> uint32_t`, `count(size_t i) const -> size_t` (run `i`, 0 = oldest).
- Produces in `sample_store.h`:

```cpp
namespace pk {
// Sector-addressed sample storage. Capacity per sector is the store's C.
struct FlashDev {
  virtual ~FlashDev() = default;
  virtual bool erase(size_t sector) = 0;
  virtual bool write(size_t sector, const Sample* s, size_t count) = 0;  // sector erased before
  virtual bool read(size_t sector, size_t offset, Sample* out, size_t count) = 0;
};

// N RAM samples, K index runs in RAM, S flash sectors, C samples per sector.
template <size_t N, size_t K, size_t S, size_t C>
class SampleStore {
 public:
  SampleStore(FlashDev* flash, size_t history);  // flash may be null: no flash tier
  void clear();                                   // forgets every sample; cursor = 0
  void push(uint32_t index, const Sample& s);     // index > every index held
  // The next run of consecutive samples at or after the cursor: copies up to `max`, sets
  // *first to the first one's index and *at_end to whether the run reaches the newest
  // sample held. Returns the count, 0 when nothing is held at or after the cursor.
  size_t peek(Sample* out, size_t max, uint32_t* first, bool* at_end);
  void advance(uint32_t first, size_t n);         // cursor = first + n
  void seek(uint32_t index);                      // cursor = index
  uint32_t cursor() const;
  bool empty() const;
  uint32_t oldest() const;                        // index of the oldest sample held
  uint32_t backlog() const;                       // samples held with index >= cursor
  bool flash_active() const;                      // the flash log holds samples
  bool service();                                 // erase ahead; true when it erased
  uint32_t take_lost();                           // unsent samples lost since the last call
};
}
```

- Produces in `fake_flash.h`: `template <size_t S, size_t C> struct FakeFlash : pk::FlashDev` backed by arrays, with public counters `erases`, `writes`, `reads`, `last_written` (the sector of the last successful write), a `fail_next` counter (that many following calls return false and change nothing), and it returns false from `write` on a sector that was not erased since its last write.

Test fixture used in this task and the next: `using Store = SampleStore<8, 4, 4, 4>;` history 3, `make_sample(i)` gives `v[k] = i + k`, helper `push_range(store, a, b)` pushes indices `a..b-1`, helper `send(store, max)` does `peek` then `advance` and returns `{first, n, at_end}`.

- [ ] **Step 1:** Add tests for `peek_at` and the `Segments` accessors to `test_proto` (ring of 4 holding 10, 20, 30 after one pop: `peek_at(1, out, 5)` returns 2 samples, 20 and 30; segments after `append` of 5, 6, 9: `size() == 2`, `first(0) == 5`, `count(0) == 2`, `first(1) == 9`, `count(1) == 1`). Run, see them fail, implement, see them pass.
- [ ] **Step 2: Write the failing store tests** in `test/test_store/test_main.cpp`, flash pointer null unless said:

  - `test_store_live`: push 0..4; `send(3)` gives first 0, n 3, at_end false; `backlog() == 2`; `send(19)` gives first 3, n 2, at_end true; `oldest() == 0`; `take_lost() == 0`.
  - `test_store_keeps_history_and_discards_sent`: push 0..7; `send(19)` (first 0, n 8); push 8..11; `oldest() == 4`, `backlog() == 4`, `take_lost() == 0`; `seek(5)`; `backlog() == 7`; `send(19)` gives first 5, n 7.
  - `test_store_seek_before_oldest_and_past_newest`: same state (holding 4..11); `seek(1)`: `backlog() == 8`, `send(19)` first 4, n 8; `seek(500)`: `backlog() == 0`, `peek` returns 0; push 12: `peek` still returns 0 and `backlog() == 0` (12 < 500).
  - `test_store_gap_in_ram`: push 0, 1, 2, 10, 11; `send(19)` first 0, n 3, at_end false; `send(19)` first 10, n 2, at_end true; `seek(5)`; `send(19)` first 10.
  - `test_store_runs_exhausted`: push 0, 10, 20, 30, 40: the oldest run (sample 0, unsent) made way: `take_lost() == 1`, `oldest() == 10`, `backlog() == 4`; push 41: `take_lost() == 0`, `backlog() == 5`.
  - `test_store_runs_exhausted_sent_run_costs_nothing`: push 0, 1, 2, 10, 20, 30; `send(19)` (first 0, n 3); push 40: `take_lost() == 0`, `oldest() == 10`, `backlog() == 4`.
  - `test_store_recovers_after_many_gaps`: `SampleStore<8, 2, 4, 4>`: push 0..6, then 20, then 100..109: `take_lost() == 10`, `oldest() == 102`, `backlog() == 8`, `send(19)` first 102, n 8, at_end true.
  - `test_store_without_flash_counts_unsent_overflow`: push 0..8: `take_lost() == 1`, `oldest() == 1`, `backlog() == 8`, `send(19)` first 1.
  - `test_store_clear`: push 0..5, `seek(3)`, `clear()`: `empty()`, `cursor() == 0`, `backlog() == 0`; push 0 works again (`oldest() == 0`).

- [ ] **Step 3:** Run `pio test -e native -f test_store`. Expected: compile error. Implement the RAM tier and the null-flash rule in `sample_store.h` (use `RingBuffer<N>` and `Segments<K>`; the flash rules of Task 3 are not written yet). Run again. Expected: 9 pass.
- [ ] **Step 4: Commit** (`store: RAM ring with send cursor and history`).

### Task 3: `SampleStore`, flash tier

**Files:**
- Modify: `firmware/lib/proto/sample_store.h`, `firmware/test/test_store/test_main.cpp`

**Interfaces:**
- Consumes: Task 2's `SampleStore`, `FakeFlash<4, 4>`.
- Produces: the store rules of "Design decisions" in full. No signature changes.

- [ ] **Step 1: Write the failing tests** (store built with `&fake`, history 3):

  - `test_store_spills_to_flash`: push 0..11. `fake.erases == 1`, `fake.writes == 1`, `flash_active()`, `oldest() == 0`, `backlog() == 12`, `take_lost() == 0`. `service()` returns true and `fake.erases == 2`; `service()` again returns false. `send(3)` first 0, n 3, at_end false; `send(19)` first 3, n 1 (sector end); `send(19)` first 4, n 8, at_end true.
  - `test_store_no_flash_when_keeping_up`: push 0..7, `send(19)`, then 200 times: push one, `send(19)`. `fake.erases == 0`, `fake.writes == 0`, `!flash_active()`.
  - `test_store_flash_keeps_history_until_ram_has_it`: push 0..11; `send(19)` (first 0, n 4), `send(2)` (first 4, n 2; cursor 6); push 12, 13 (samples 4 and 5 are sent, but the ring would hold fewer than 3 sent samples without them, so they go to staging): `flash_active()`, `oldest() == 0`, `backlog() == 8`. `seek(1)`: `send(19)` first 1, n 3; `send(19)` first 4, n 10, at_end true (staging then the ring; cursor 14). push 14: `!flash_active()`, `oldest() == 7`, `fake.writes == 1` (staging was never written), `take_lost() == 0`.
  - `test_store_flash_log_forgotten_when_caught_up`: push 0..11; send everything (cursor 12); push 12: `!flash_active()`, `oldest() == 5`, `fake.writes == 1`.
  - `test_store_rewind_into_flash`: push 0..11; send everything; `seek(2)`: `backlog() == 10`, `send(19)` first 2, n 2; `send(19)` first 4, n 8.
  - `test_store_flash_ring_full_loses_oldest`: push 0..23 without sending: `take_lost() == 4`, `oldest() == 4`, `backlog() == 20`, `fake.erases == 4`, `fake.writes == 4`; `send(19)` first 4, n 4 (cursor 8). `service()` true (`fake.erases == 5`). push 24..27: the sector forgotten now (4..7) was sent: `take_lost() == 0`, `oldest() == 8`. push 28..31: `take_lost() == 4`, `oldest() == 12`, `backlog() == 20`.
  - `test_store_sent_samples_in_lost_sector_not_counted`: push 0..11; `send(2)` twice (first 0, n 2; first 2, n 2; cursor 4); push 12..23: the forgotten sector 0..3 was sent, so `take_lost() == 0`, `oldest() == 4`.
  - `test_store_runs_exhausted_spills_run_to_flash`: push 0, 1, 2, 3, 4, 10, 20, 30 (ring full, 4 runs), push 40: the oldest run went to flash and staging: `take_lost() == 0`, `oldest() == 0`, `backlog() == 9`, `flash_active()`, `fake.writes == 1`; sends with max 19 give first 0, n 4; first 4, n 1; first 10, n 1; first 20, n 1; first 30, n 1; first 40, n 1, at_end true.
  - `test_store_gap_closes_sector_early`: push 0, 1, 2, 10, 11, 12, 13, 14 (ring full), then push 15, 16, 17, 18: `fake.writes == 1`; `send(19)` first 0, n 3, at_end false; `send(19)` first 10, n 9, at_end true (staging then the ring).
  - `test_store_reader_at_staging_reaches_the_ring`: `SampleStore<8, 4, 8, 4>` with `FakeFlash<8, 4>`, history 4: push 0..19; then 30 times: push the next two indices, `send(4)`. The first 10 sends have n 4 (the backlog goes 18, 16, … 0), the next 20 have n 2; after the 30 rounds `backlog() == 0`, `take_lost() == 0`, `!flash_active()`, and `fake.writes` is the same after round 30 as after round 10 (the flash is no longer written once the reader is in the ring).
  - `test_store_flash_failures_are_counted`: (a) `fake.fail_next = 1`, push 0..11: `take_lost() == 4`, `oldest() == 4`, `!flash_active()`; push 12..15: `take_lost() == 0`, `fake.writes == 1`, `oldest() == 4`. (b) fresh store and fake, push 0..11, `fake.fail_next = 1`, `send(19)` gives first 4, n 8; `take_lost() == 4`; `cursor() == 12` after it.
  - `test_store_clear_keeps_ring_position`: push 0..11 (sector 0 written), `clear()`, push 0..11: the second write went to sector 1 (`fake` records the last written sector), and `oldest() == 0`.

- [ ] **Step 2:** Run `pio test -e native -f test_store`. Expected: the new tests fail (losses counted where flash should hold the samples).
- [ ] **Step 3:** Implement the flash tier: directory `{uint32_t first; uint16_t count;}` per sector, tail sector, closed-sector count, staging array of `C` samples with its first index and count, and whether the write sector is erased. Follow the rules in "Design decisions" exactly; "unsent samples in a run `[f, f + c)`" is `c − clamp(cursor − f, 0, c)`.
- [ ] **Step 4:** Run `pio test -e native -f test_store`. Expected: 21 pass. Run the whole `pio test -e native`. Expected: all pass.
- [ ] **Step 5: Commit** (`store: flash ring behind the RAM ring`).

### Task 4: `BoxCore`

**Files:**
- Create: `firmware/lib/proto/box_core.h`, `firmware/test/test_core/test_main.cpp`

**Interfaces:**
- Consumes: `SampleStore` (Tasks 2–3), `encode_imu`, `BufferFields` (Task 1).
- Produces:

```cpp
namespace pk {
template <class Store>
class BoxCore {
 public:
  explicit BoxCore(Store& store);
  void start(uint32_t run_id);          // new run: store cleared, index 0, seq 0, dropped 0
  void stop();                          // stream off, store cleared, not waiting
  bool resume(uint32_t next_index);     // false and no change when not streaming
  void link_lost();                     // waiting = streaming
  void skip(uint32_t n);                // n frames lost in the sensor before the next sample
  void add(const Sample* s, size_t n);  // n new samples; ignored when not streaming
  // Encodes the next IMU packet into `out` (kImuHeader + max_samples * kSampleBytes bytes).
  // Returns its length, or 0: not streaming, waiting, nothing to send, or fewer than
  // max_samples are left and allow_partial is false. Does not move the cursor.
  size_t next_packet(uint8_t* out, size_t max_samples, bool allow_partial);
  void packet_sent();                   // the packet of the last next_packet() went out
  bool service();                       // store.service() when streaming
  bool streaming() const;
  bool waiting() const;
  uint32_t run_id() const;              // 0 before the first start
  uint32_t sample_index() const;        // index of the next sample
  uint32_t dropped() const;
  BufferFields buffer_fields() const;
};
}
```

- [ ] **Step 1: Write the failing tests** (`Store = SampleStore<8, 4, 4, 4>`, history 3, `FakeFlash<4, 4>`; helper `decode(pkt)` reads seq, first, n, flags back; helper `feed(core, n)` adds `n` samples whose values are `make_sample(index)`):

  - `test_core_start_and_packets`: before `start`: `!streaming()`, `run_id() == 0`, `add` ignored (`sample_index() == 0`). `start(7)`; `feed(5)`; `next_packet(out, 3, false)` returns 44 with seq 0, first 0, n 3, flags 0 and the sample bytes of indices 0..2; called again without `packet_sent()` it returns the same bytes; `packet_sent()`; `next_packet(out, 3, false) == 0`; `next_packet(out, 3, true)` gives seq 1, first 3, n 2.
  - `test_core_link_lost_then_resume`: `start(7)`, `feed(4)`, send one packet of 3 (cursor 3), `link_lost()`: `waiting()`, `next_packet(out, 19, true) == 0`; `feed(6)`; `resume(2)` returns true, `!waiting()`; packets then carry first 2 with n 8 (max 19) and seq 1.
  - `test_core_resume_clamps`: `start(7)`, `feed(20)` with nothing sent (store holds 0..19 across flash and RAM); `resume(1000)`: `next_packet == 0`, `buffer_fields().backlog == 0`; `feed(1)`: packet first 20, n 1 (the flash log is forgotten by that push: `buffer_fields().oldest_index == 13`). Then `resume(0)`: the next packet has first 13, n 8.
  - `test_core_resume_when_stopped`: `resume(5)` before `start` returns false; after `start(7)`, `stop()`: `resume(0)` returns false, `!streaming()`, `buffer_fields().backlog == 0`, `run_id() == 7`.
  - `test_core_link_lost_twice_and_double_resume`: `start(7)`, `feed(10)`, `link_lost()`, `resume(0)`, send one packet with max 4 (first 0, n 4: staging then the ring), `link_lost()`, `feed(3)`, `resume(4)`, `resume(4)`: with max 4 the next packets are first 4, n 4; first 8, n 4; first 12, n 1; then none; seq 1, 2, 3.
  - `test_core_skip_marks_loss`: `start(7)`, `feed(2)`, `skip(3)`, `feed(2)`: `sample_index() == 7`, `dropped() == 3`; the first packet built after the loss carries the flag, so the packets are first 0, n 2, flags 1, then first 5, n 2, flags 0.
  - `test_core_store_loss_counts`: store without flash (`nullptr`), `start(7)`, `feed(9)` unsent: `dropped() == 1`, first packet has flags 1 and first 1.
  - `test_core_restart_run`: `start(7)`, `feed(5)`, send, `start(9)`: `run_id() == 9`, `sample_index() == 0`, `dropped() == 0`, next packet after `feed(1)` has seq 0, first 0.
  - `test_core_buffer_fields`: `start(7)`, `feed(12)` (spilled to flash), `link_lost()`: flags == 3, run_id 7, oldest_index 0, backlog 12; after `stop()`: flags 0, backlog 0, oldest_index == `sample_index()`.

- [ ] **Step 2:** Run `pio test -e native -f test_core`. Expected: compile error. Implement `box_core.h`: after every store call that can lose samples, add `store.take_lost()` to `dropped` and set the loss flag; `packet_sent()` clears the flag and increments `seq`. Run again. Expected: 9 pass.
- [ ] **Step 3: Commit** (`core: run state, resume and packets over the store`).

### Task 5: The parity trace (C++ side)

**Files:**
- Modify: `firmware/test/test_core/test_main.cpp`
- Create: `firmware/test/test_core/box_trace.inc`, `firmware/test/test_core/trace.h`

**Interfaces:**
- Consumes: `BoxCore`, `SampleStore<16, 4, 6, 8>` with history 6, `FakeFlash<6, 8>`.
- Produces: `box_trace.inc`, a C++ raw string literal (`R"TRACE(` on the first line, `)TRACE"` on the last) whose lines between are `op args | result`. Kotlin (Task 7) reads the same file and skips the first and last line.

Operations and their result text (numbers in decimal, single spaces; an empty result is written as `-`):

| Line | Does | Result |
|---|---|---|
| `start R` | `core.start(R)` | `-` |
| `stop` | `core.stop()` | `-` |
| `lost` | `core.link_lost()` | `-` |
| `resume I` | `core.resume(I)` | `1` or `0`, then `dropped` |
| `skip N` | `core.skip(N)` | `-` |
| `add N` | `core.add` of N samples; sample with index `i` has `v[k] = (i * 6 + k) % 32768` | `-` |
| `pkt M P` | `next_packet(out, M, P)`, then `packet_sent()` if it returned a packet | `-` or `seq first n flags sum`, `sum` = sum of the packet's sample values as u32 |
| `peek M P` | `next_packet(out, M, P)` only | same as `pkt` |
| `service` | `core.service()` | `1` or `0` |
| `buf` | `core.buffer_fields()` | `flags run_id oldest backlog` |
| `stat` | | `streaming sample_index dropped` |

- [ ] **Step 1:** In `trace.h` write `std::string run_trace()`: it builds the operation list, runs it on a fresh core, and returns the full `.inc` text. The list is a fixed scenario followed by generated operations:
  - Scenario, in this order, each followed by `buf` and `stat`: `resume 0`; `start 7`; `add 5`; `pkt 3 0`; `pkt 3 0`; `pkt 3 1`; `add 30` (spills); `service`; `pkt 5 1` ×3; `lost`; `add 60` (flash ring overflows); `pkt 5 1`; `resume 30`; `pkt 5 1` ×30 (catch-up to the end); `add 4` then `pkt 5 1`, five times (flash log forgotten); `resume 105` (rewind in RAM); `pkt 5 1` ×4; `skip 3`; `add 4`; `pkt 5 1` ×2; `resume 100000`; `add 1`; `pkt 5 1`; `stop`; `add 3`; `resume 0`; `start 9`; `add 2`; `peek 5 1`; `peek 5 1`; `pkt 5 1`; `add 40`; `pkt 5 1` ×8; `add 2`; `resume 20` twice (sent samples that are gone are counted, once); `pkt 5 1`; `resume 10`; `pkt 5 1`.
  - Then 600 generated operations from `lcg = lcg * 1664525 + 1013904223` (u32, seed 12345), each draw being `lcg >> 8`: `r = draw % 100`; `r < 40`: `add (1 + draw % 12)`; `< 70`: `pkt (1 + draw % 5) (draw % 2)`; `< 75`: `peek` with the same two draws; `< 80`: `service`; `< 84`: `lost`; `< 90`: `resume` of `sample_index − draw % 40` (0 if that is negative), plus `draw % 5` when a further `draw % 4 == 0`; `< 93`: `skip (1 + draw % 4)`; `< 94`: `stop`; `< 96`: `start (1 + draw % 1000)`; otherwise `buf`. After every tenth generated operation add `buf` and `stat`.
- [ ] **Step 2:** In `test_main.cpp`: before `UNITY_BEGIN`, if the environment variable `PK_TRACE_FILL` is set, print `run_trace()` to stdout and return 0. Add `test_trace_matches_committed_file`: `TEST_ASSERT_EQUAL_STRING(kCommittedTrace, run_trace().c_str())` where `kCommittedTrace` is `#include "box_trace.inc"`. Create `box_trace.inc` holding an empty raw string.
- [ ] **Step 3:** Run `pio test -e native -f test_core`. Expected: `test_trace_matches_committed_file` FAILS (the committed file is empty).
- [ ] **Step 4:** Fill the file: `PK_TRACE_FILL=1 .pio/build/native/program > test/test_core/box_trace.inc`, then run the test again. Expected: PASS. Check these lines of the scenario (worked out by hand from the rules): the first `pkt 3 0` reads `0 0 3 0` plus the sum, the second `-`, the third (`pkt 3 1`) `1 3 2 0`; after `add 30` the `buf` is `2 7 0 30` (the sent samples 0..4 are kept: the ring cannot hold the history); after `add 60` the `buf` is `3 7 32 63` and the `stat` is `1 95 16`; the `pkt 5 1` right after it is `-` (waiting); `resume 30` reads `1 16` and the first packet after it is `5 32 5 1`; after the fifth `add 4` the `buf` is `0 7 99 4`; the packet with seq 16 during that catch-up is `16 77 5 0` (it reads staging then the ring); `resume 105` reads `1 16` and the first packet after it is `25 105 5 0`; the packet after `skip 3` and `add 4` is `27 118 4 1`; after `resume 100000` and `add 1` it is `28 122 1 0`; after `stop` the `buf` is `0 7 123 0`; the two `peek` and the `pkt` after `start 9` read `0 0 2 0` each; after `add 40` the `buf` is `2 9 0 40`, and after the eight packets and `add 2` it is `0 9 28 10` (the flash log with samples 0..27 was forgotten); both `resume 20` read `1 8` (samples 20..27 counted once) and the packet after them is `9 28 5 1`; `resume 10` reads `1 18` and the packet after it is `10 28 5 1`. If one of these does not hold, the bug is in Tasks 2–4: fix it there with a failing unit test first, then refill.
- [ ] **Step 5: Commit** (`core: trace of operations for parity with the simulator`).

### Task 6: Firmware integration

**Files:**
- Create: `firmware/partitions.csv`, `firmware/src/flash_ring.h`, `firmware/src/flash_ring.cpp`
- Modify: `firmware/platformio.ini`, `firmware/src/config.h`, `firmware/src/main.cpp`, `firmware/src/ble_link.h`, `firmware/src/ble_link.cpp`

**Interfaces:**
- Consumes: `pk::SampleStore<kRamSamples, kSegments, kFlashSectors, kSectorSamples>`, `pk::BoxCore`, `pk::encode_buffer`, `pk::Op::Resume`.
- Produces: `class PartitionFlash : public pk::FlashDev { public: bool begin(); ... }` (`begin()` finds the partition by label `pkring`, type data, subtype 0x40, and returns false when it is missing or smaller than `kFlashSectors * 4096`); `BleLink::send_buffer(const uint8_t*, size_t)`; `BleLink::connection() -> uint32_t` (the number of the live connection, counted from 1 and set in the NimBLE connect and disconnect callbacks; 0 when nobody is connected).

- [ ] **Step 1:** `firmware/partitions.csv` and `board_build.partitions = partitions.csv` under `[env:c3]`:

```
# Name,   Type, SubType,  Offset,   Size
nvs,      data, nvs,      0x9000,   0x5000,
otadata,  data, ota,      0xe000,   0x2000,
app0,     app,  ota_0,    0x10000,  0x140000,
pkring,   data, 0x40,     0x150000, 0x2A0000,
coredump, data, coredump, 0x3F0000, 0x10000,
```

  The offsets of the bootloader, table, `otadata` and `app0` are the default ones, so `scripts/merge_bin.sh` and the flasher manifest (already one full image at offset 0) need no change.
- [ ] **Step 2:** `config.h`: remove `kRingSamples`; add `kRamSamples = 8000`, `kSegments = 16`, `kFlashSectors = 672`, `kSectorSamples = 340`, `kHistorySamples = 4000`, `kAbandonMs = 30 * 60 * 1000`, `kUuidBuffer = PK_UUID(5)`; `kMaxPacketsPerLoop = 8`.
- [ ] **Step 3:** `flash_ring.cpp`: `erase` = `esp_partition_erase_range(part, sector * 4096, 4096)`, `write` = `esp_partition_write(part, sector * 4096, s, count * 12)`, `read` = `esp_partition_read(part, sector * 4096 + offset * 12, out, count * 12)`; each returns `err == ESP_OK`; `static_assert(sizeof(pk::Sample) == 12)`.
- [ ] **Step 4:** `ble_link`: add the `buffer` characteristic (read + notify, initial value 16 zero bytes) and `send_buffer` (same pattern as `send_status`; both return false when somebody is connected and the notification could not be queued). Connections are numbered from 1: `connection()` gives the number of the live one (0 when nobody is connected, a `std::atomic` written in `onConnect` and `onDisconnect`), the command handler gets the number of the connection the command was written on, and `send_imu` takes the number of the connection to send to.
- [ ] **Step 5:** `main.cpp`: replace `ring`, `segments`, `streaming`, `seq`, `sample_index`, `dropped`, `overflow_pending` with a `PartitionFlash`, the store and a `BoxCore`. Behaviour to implement:
  - `setup()`: `flash.begin()`; build the store with `&flash`, or with `nullptr` when `begin()` failed. Log one line: `[flash] pkring: 672 sectors` or `[flash] no pkring partition: RAM buffer only (reflash the full image)`. After `ble.begin`, log `[boot] free heap %u` (`ESP.getFreeHeap()`).
  - `start`: as today (flush FIFO, timers) and `core.start(id)` with `id = esp_random()`, replaced by 1 if it is 0.
  - `stop`, `set_config`: `core.stop()` where `streaming = false` was set.
  - `resume`: `core.resume(c.next_index)`; log the index and the result.
  - Commands: each is queued with its connection number and applied in the loop only if that is still the live connection; `start` and `resume` record it as the stream's connection.
  - Link loss: at the start of each pass and before each command, when the core is streaming and not waiting and the stream's connection is not the live one: `core.link_lost(); waiting_since_ms = now;` (so the time is set only when the stream begins to wait). The "link lost: streaming stopped" branch is removed.
  - Abandon: `core.waiting()` and `now − waiting_since_ms >= kAbandonMs`, connected or not: `core.stop()`, log `[ble] no resume for 30 min: stream stopped`. (A client that is connected but silent must not keep the flash ring turning.)
  - Sensor: read whenever `core.streaming()` (connected or not); `read_imu()` calls `core.skip(lost)` and `core.add(frames, n)` and keeps its time bookkeeping (`prev_read_us`, `time_us`) as it is; `resume_stream_after_reinit()` calls `core.skip(lost)`.
  - Flash erase: call `core.service()` only in a loop pass that has just read the sensor FIFO (the FIFO is empty then, so a sector erase has the whole 200 ms).
  - Sending: to the stream's connection, and only when no status or buffer notification is owed, up to `kMaxPacketsPerLoop` times: `len = core.next_packet(pkt, ble.max_samples(), now − last_send_ms >= kSendMaxAgeMs)`; stop at 0; `ble.send_imu`; on success `core.packet_sent()` and `last_send_ms = now`, on failure stop.
  - Status: `f.flags` bit0 from `core.streaming()`, `dropped` and `sample_index` from the core; after `ble.send_status`, encode `core.buffer_fields()` and `ble.send_buffer`. Both are due once a second and after every command, go out before the IMU packets of the pass, and stay owed until the Bluetooth stack has taken them. `platformio.ini` sets `CONFIG_BT_NIMBLE_MSYS1_BLOCK_COUNT=24` (the stack's buffer pool, 12 by default).
- [ ] **Step 6:** Run `cd firmware && pio test -e native && pio run -e c3 && bash scripts/merge_bin.sh`. Expected: tests pass; the build prints `RAM:` at about 46 % (about 151,000 of 327,680 bytes) and `Flash:` under 45 % of 1,310,720; `merge_bin.sh` writes `merged.bin`. If `RAM:` is above 55 %, stop and report (the heap left for Bluetooth would be too small).
- [ ] **Step 7:** Check the table inside the image: `python3 ~/.platformio/packages/framework-arduinoespressif32/tools/gen_esp32part.py .pio/build/c3/partitions.bin` prints the five rows of Step 1.
- [ ] **Step 8:** Run `cd app && npm test`. Expected: PASS (the record page is untouched).
- [ ] **Step 9: Commit** (`firmware: keep sampling through a drop, flash ring, resume`).

### Task 7: Kotlin port of the store and the core, with trace parity

**Files:**
- Create: `android/box/build.gradle.kts`, `android/box/src/main/kotlin/org/powerkettle/box/SampleStore.kt`, `BoxCore.kt`, `Wire.kt`, `android/box/src/test/kotlin/org/powerkettle/box/TraceParityTest.kt`, `WireTest.kt`
- Modify: `android/settings.gradle.kts` (`include(":box")`), `.github/workflows/ci.yml` (kotlin job: `./gradlew :analysis:test :cli:test :box:test`)

**Interfaces:**
- Consumes: `box_trace.inc` (Task 5), `org.powerkettle.analysis` decoders.
- Produces (`org.powerkettle.box`):

```kotlin
class SampleStore(ramSamples: Int, segments: Int, flashSectors: Int, sectorSamples: Int, history: Int) {
    var flashErases: Int; var flashWrites: Int      // counters of the in-memory flash
    // the C++ operations with the same names and rules; flash never fails and is always present
}
class BoxCore(val store: SampleStore) {
    val streaming: Boolean; val waiting: Boolean
    val runId: Long; val sampleIndex: Long; val dropped: Long
    fun start(runId: Long); fun stop(); fun resume(nextIndex: Long): Boolean; fun linkLost()
    fun skip(n: Int)
    fun add(rows: ShortArray, offsetRows: Int, n: Int)     // n rows of 6 values
    fun nextPacket(maxSamples: Int, allowPartial: Boolean): ByteArray?
    fun packetSent()
    fun service(): Boolean
    fun bufferState(): ByteArray                           // the 16 bytes
}
fun encodeImuPacket(seq: Int, firstIndex: Long, flags: Int, rows: ShortArray, offsetRows: Int, n: Int): ByteArray
fun encodeStatus(flags: Int, batteryMv: Int, odrHz: Int, accRangeG: Int, gyroRangeDps: Int, tempRaw: Int,
                 dropped: Long, sampleIndex: Long, timeUs: Long): ByteArray
fun encodeBufferState(flags: Int, runId: Long, oldestIndex: Long, backlog: Long): ByteArray
```

- `build.gradle.kts`: like `android/cli/build.gradle.kts` without the `application` plugin and the oracle wiring; `implementation(project(":analysis"))`; the test task gets `systemProperty("repo.root", rootProject.projectDir.parentFile.absolutePath)` and declares `firmware/test/test_core/box_trace.inc` as an input file.

- [ ] **Step 1: Write the failing tests.** `WireTest`: `encodeImuPacket(0x1234, 1000, 1, rows of (1..6) and (-1..-6), 0, 2)` equals the 32 bytes of `kGoldenImu` in `firmware/test/test_proto/test_main.cpp`; `encodeStatus(1, 3987, 400, 16, 2000, -512, 7, 123456, 9876543210)` equals `kGoldenStatus`; `encodeBufferState(3, 0x12345678, 1000, 70000)` equals `kGoldenBuffer`; each decodes back with the `:analysis` decoder. `TraceParityTest.replaysTheFirmwareTrace`: reads the `.inc`, drops the first and last line, and for each `op args | result` line runs the operation on a `BoxCore(SampleStore(16, 4, 6, 8, 6))` and asserts the formatted result equals the text, reporting the line number on a mismatch; it also asserts the file has more than 700 lines.
- [ ] **Step 2:** Run `cd android && ./gradlew :box:test`. Expected: compile error.
- [ ] **Step 3:** Implement `Wire.kt`, then `SampleStore.kt` and `BoxCore.kt` as a line-by-line port of the C++ classes (same rule order; indices as `Long` masked to 32 bits where the C++ wraps). No flash-failure paths.
- [ ] **Step 4:** Run `./gradlew :box:test`. Expected: PASS. On a mismatch the C++ is the reference: fix the Kotlin.
- [ ] **Step 5: Commit** (`box: Kotlin port of the store and the core, checked against the firmware trace`).

### Task 8: `SimBox`, the simulated box

**Files:**
- Create: `android/box/src/main/kotlin/org/powerkettle/box/SimBox.kt`, `android/box/src/test/kotlin/org/powerkettle/box/SimBoxTest.kt`, `TestPhone.kt`

**Interfaces:**
- Consumes: `BoxCore`, `SampleStore`, `Wire.kt`, `org.powerkettle.analysis.Run`; the command bytes of `docs/hardware/ble-protocol.md` (the simulator parses them itself, with the firmware's validity rules).
- Produces:

```kotlin
data class SimBoxConfig(
    val ramSamples: Int = 8000, val segments: Int = 16, val flashSectors: Int = 672,
    val sectorSamples: Int = 340, val historySamples: Int = 4000,
    val odrHz: Int = 400, val statusPeriodMs: Long = 1000, val abandonMs: Long = 30 * 60_000L,
)

/** A box that measures [source]'s rows; time passes only through [advance]. */
class SimBox(private val source: Run, val config: SimBoxConfig = SimBoxConfig(), seed: Long = 1) {
    interface Listener {
        fun onImu(packet: ByteArray)
        fun onStatus(status: ByteArray)
        fun onBuffer(buffer: ByteArray)
        fun onDisconnected()
    }
    val connected: Boolean
    fun connect(listener: Listener, mtu: Int = 247)   // IllegalStateException when already connected
    fun disconnect()                                   // link lost; the listener's onDisconnected runs
    fun disconnectAfterLosing(packetsInTheAir: Int)    // the link dies now; the box sees it after that many more packets
    fun writeControl(bytes: ByteArray)                 // queued for the next tick; IllegalStateException when not connected
    fun readStatus(): ByteArray
    fun readBuffer(): ByteArray
    fun advance(ms: Long)
    fun restart()                                      // power cycle: link lost, buffers, indices and run id gone
    fun sensorLoss(frames: Int)                        // the next frames are lost in the sensor
    var packetsPerSecond: Int                          // link throughput, default 120
    var dropNotifications: Int                         // that many next IMU packets are sent but never arrive
    var dropControlWrites: Int                         // that many next control writes never arrive
    val flashErases: Int; val flashWrites: Int
    val runStartRow: Long                              // source row of the current run's sample 0
}
```

Behaviour, in 5 ms ticks inside `advance`. Nothing happens inside a call from the client. Each tick runs in the order of the firmware loop: a link loss is taken in; the control writes queued since the last tick are applied (those from a connection that has ended are dropped); a stream whose connection is not the live one becomes `waiting`; rows; `service`; a due status and buffer notification; IMU packets.
- Rows: the source position is `floor(time since the first start × source.rateHz)` and keeps moving whether or not a stream runs (a restart loses what passed). Past the last row the last row repeats. While streaming, the rows due in the tick go to `core.add`; frames set by `sensorLoss` go to `core.skip` instead and consume their rows.
- `core.service()` once per tick.
- Sending when connected: a budget grows by `packetsPerSecond × 0.005` per tick, capped at 4; while it is at least 1, `core.nextPacket(maxSamplesForMtu, time since the last send >= 50 ms)`; a packet costs 1, is delivered to the listener unless `dropNotifications > 0` (then that counter goes down), and `core.packetSent()` follows in both cases.
- Status and buffer: built on every read; notified every `statusPeriodMs` and in the tick that applies a command, before that tick's IMU packets. Status: flags bit0 streaming, battery 3900 mV, `odrHz`, the source's ranges, temperature raw 0, `dropped`, `sample_index`, `time_us = run start + sample_index × 1e6 / source.rateHz`.
- Commands: the five of `docs/hardware/ble-protocol.md`; `start` takes the run id from `Random(seed)` (never 0); invalid bytes are ignored but still answered with status and buffer.
- After `disconnect()` the box calls `core.linkLost()` at its next tick; a stream that has been waiting for `abandonMs` is stopped, whether a client is connected or not. The time runs from when the stream began to wait; a later link loss does not restart it. `disconnectAfterLosing(n)`: until the box has sent `n` more IMU packets nothing arrives on either side (no packet, no notification, no control write); then it is a `disconnect()`.

`TestPhone` (test source, the reference client): implements `Listener`; keeps `records: MutableList<RawRecord>` (IMU and status records with the sim time as `phoneMs`), `nextIndex`, `runId`. `sync(mtu = 247)`: connect, read status and buffer, then `resume(nextIndex)` if the status says streaming and the buffer's run id equals `runId`, else `startNewRun()`. `startNewRun()`: connect if needed, read the buffer, write `start`, set `nextIndex = 0`, and take as `runId` the first buffer notification whose run id differs from the one read; IMU packets until then are not recorded. It follows the client rules of `docs/hardware/ble-protocol.md`: after `resume` on a new connection the first IMU packet is the answer, and a `resume` is written again when a buffer notification still says `waiting` a second later; when an answer starts above `nextIndex` it stores nothing and writes the same `resume` once more (the first packet of the answer may have been lost on the way), and only when the second answer also starts above `nextIndex` is the gap recorded as gone for good (`goneForGood`); a packet below `nextIndex` is never recorded, and fails the test unless a `resume` was written twice. With `healGaps = true`, a packet above `nextIndex` makes it write `resume(nextIndex)` and set aside what arrives until a packet goes back (starts below the end of the one before it); with no such packet after 2 s it writes `resume` once more, and 2 s later it keeps what was set aside and records the gap. `recording()` returns `toRecording(RawLog(meta, records))`.

Test source for all tests: a synthetic `Run` of `rows` rows with `raw[r * 6 + k] = ((r * 6 + k) % 30000).toShort()`, `rateHz = 400.0`, ranges 16 g and 2000 dps. Helper `assertRowsMatch(run, source, offset)`: every sample of `run` with index `i` equals source row `offset + i`.

- [ ] **Step 1: Write the failing tests** in `SimBoxTest.kt`:

  - `liveStreamIsOneRunWithoutGaps`: sync, advance 60 s: one run, no gaps, 24,000 samples ± 19, rows match, `flashErases == 0`, fitted rate within 0.01 Hz of 400.
  - `shortDropNeverTouchesFlash`: 30 s live, disconnect, 5 s, sync, 30 s: one run, no gaps, rows match, `flashWrites == 0`, no buffer notification with bit1 set.
  - `fifteenSecondDropWritesFlashAndLosesNothing`: the same with 15 s: `flashWrites > 0` (the sent history went to flash), no gaps.
  - `packetsInTheAirSurviveADrop`: 30 s live, the link dies with 10 packets in the air, then 21 s, 60 s or 480 s without a link, sync: one run, no gaps, `dropped == 0`.
  - `oneMinuteDropLosesNothing`: 30 s, drop 60 s, sync, advance 60 s: one run, no gaps, rows match, `flashWrites > 0`.
  - `eightMinuteDropLosesNothingAndCatchesUpWithinTwoMinutes`: 30 s, drop 480 s, sync, then advance in 1 s steps until the buffer's backlog is under 100: at most 120 steps; one run, no gaps, rows match, status `dropped == 0`.
  - `twelveMinuteDropShowsOneExplicitGap`: 30 s, drop 720 s, sync, advance 180 s: one run with one or two gaps (the sector being sent when the ring overwrites it makes a second, adjacent one); the gaps' total size equals the status `dropped`; rows match everywhere; at least 228,000 samples of the drop arrived.
  - `rewindAfterThePhoneLostItsLastSeconds`: 60 s live; the phone forgets its last 2 s (drop the records whose first index is ≥ `nextIndex − 800`, set `nextIndex` to the first dropped index), disconnect, sync, 10 s: one run, no gaps, rows match. Same with 4000 samples forgotten.
  - `packetsLostInTheAirAreRecoveredByResume`: 20 s live, `dropNotifications = 5`, advance until those five packets were sent, disconnect at once (they were in the air at the drop), sync, 10 s: no gaps. Second part: `dropNotifications = 5` without disconnecting, phone with `healGaps = true`: no gaps.
  - `repeatedDropsDuringCatchUp`: 30 s, drop 120 s, then five times: sync, advance 5 s, disconnect, advance 3 s; then sync and advance 120 s: one run, no gaps, rows match.
  - `startWhileWaitingBeginsNewRun`: 30 s, disconnect, 20 s, `startNewRun()` (the web page's behaviour): the buffer's run id changed, backlog under 100, the next packet has first index 0, `recording()` has two runs.
  - `restartMidSessionGivesSecondRun`: 30 s, `restart()`, 5 s, sync: the status before `start` says not streaming and the buffer's run id is 0; after 30 s more the recording has two runs, `runStartRow` is between 13,900 and 14,100 (35 s at 400 Hz), and the second run's rows match the source at offset `runStartRow`.
  - `abandonedStreamStops`: sync, 10 s, disconnect, advance 31 min: status not streaming, backlog 0; then sync: `start` is sent and a new run begins at 0.
  - `silentClientDoesNotKeepAStreamAlive`: sync, 10 s, disconnect, advance 10 min, connect and send nothing, advance 21 min: the status notified to that client says not streaming.
  - `sensorLossIsAnExplicitGap`: 10 s, `sensorLoss(50)`, 10 s: one gap of 50 indices, status `dropped == 50`, rows match on both sides.
  - `smallMtuStillWorks`: `sync(mtu = 23)`, 5 s with `packetsPerSecond = 500`: every packet holds 1 sample, no gaps.
  - `writeWhenNotConnectedThrows`, `connectTwiceThrows`.
  - The client rules and what the simulator must not forgive: a gap that cannot be filled is accepted and the phone follows the stream again (`sensorLoss(50)` with `healGaps`); a drop longer than the buffer ends with the missing samples equal to `dropped`; a new run is known by its changed run id even when `start` is lost; a control write takes effect at the next tick; a lost `resume` is written again (after a reconnect, and for a gap); an answer whose first packet is lost on the way (after a reconnect, and on a live link) is asked for again and leaves no gap; a write from a connection that is gone is dropped; every packet on the wire has its own `seq`; a gap during catch-up is filled although packets were on their way; a gap is given up when the box never goes back; another drop while waiting does not restart the countdown, and the stream is still resumable just before the time is up; `set_config` stops the stream; invalid bytes are ignored but answered; `parseControl` reads each command and rejects wrong lengths and values; the history must be smaller than the ring.

- [ ] **Step 2:** Run `./gradlew :box:test`. Expected: compile error. Implement `SimBox.kt` and `TestPhone.kt`. Run again. Expected: PASS, the whole `:box:test` under 60 s.
- [ ] **Step 3: Commit** (`box: simulated box with drops, restarts and resume`).

### Task 9: Documents: the bench checklist and the rulings

**Files:**
- Modify: `docs/hardware/build-guide.md`, `docs/superpowers/decisions/2026-10-14-m1-m2-rulings.md`, `README.md` (one line pointing to `docs/hardware/ble-protocol.md` where the firmware is described)

- [ ] **Step 1:** Build guide, section 6 "Flash the firmware": add a note that this firmware version changes the layout of the chip's storage, so a box flashed before it must be flashed once more with the web flasher (it always writes the whole image), and that the serial log then shows `[flash] pkring: 672 sectors`.
- [ ] **Step 2:** Build guide, new section after the soak test, "Buffer checks (needs the Android app)", in the guide's style (plain steps, a pass table, what to do on a fail). Checks, each with its pass criterion:
  1. Boot log over USB shows `[flash] pkring: 672 sectors` and `[boot] free heap` of at least 60,000.
  2. The 30-minute soak test of section 8 still passes with the web record page (nothing changed for it).
  3. Short drop: recording with the app, switch the phone's Bluetooth off for 10 s, on again: the summary shows one run and no gap.
  4. One-minute drop, same: one run, no gap; the serial log shows no `[imu] FIFO loss` line during the drop (the sensor was read in time while the flash was erased).
  5. Eight-minute drop: one run, no gap; the app's catch-up display finishes within about 2 minutes; no `FIFO loss` line.
  6. Twelve-minute drop: one run with a gap of roughly 2 to 3 minutes (it may show as two gaps next to each other), shown by the app.
  7. Box switched off and on mid-session: the session continues as a second run.
  State that checks 3 to 7 wait for the app (part 3), and that if 4 or 5 fail the numbers go back to the developer (the firmware design is revisited then, as the design says).
- [ ] **Step 3:** Decisions file, new dated section "the box buffer and `resume`", in its format (ruling, why, cost if wrong), covering: the new characteristic instead of status version 2; the cursor as a sample index and the box waiting for `resume` after a drop; the store rules (when flash is used, when it is forgotten, one run per sector, directory in RAM, nothing recovered at boot); the sizes (20 s RAM, 672 sectors, 9.5 min, history 10 s) with the measured static RAM from Task 6; stopping an abandoned stream after 30 minutes (not in the design: flash wear and battery if the app dies); the trace as the tie between firmware and simulator; what is unmeasured until the bench (erase time against the 200 ms FIFO, catch-up speed, free heap).
- [ ] **Step 4:** Run `cd firmware && pio test -e native && pio run -e c3`, `cd android && ./gradlew :analysis:test :cli:test :box:test`, `cd app && npm test`. Expected: all pass.
- [ ] **Step 5: Commit** (`docs: buffer checks for the bench, protocol and rulings`).
