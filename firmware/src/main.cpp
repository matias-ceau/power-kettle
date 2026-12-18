// Power Kettle firmware: BMI160 FIFO -> sample store (RAM + flash) -> BLE notifications.
#include <Arduino.h>
#include <Wire.h>
#include <esp_timer.h>
#include <freertos/FreeRTOS.h>
#include <freertos/queue.h>

#include "battery.h"
#include "ble_link.h"
#include "bmi160.h"
#include "board.h"
#include "box_core.h"
#include "config.h"
#include "fifo_loss.h"
#include "flash_ring.h"
#include "proto.h"
#include "sample_store.h"

namespace {

using Store = pk::SampleStore<kRamSamples, kSegments, kFlashSectors, kSectorSamples>;
using Core = pk::BoxCore<Store>;

Bmi160 imu;
BleLink ble;
PartitionFlash flash;
// Run state, buffer and packets. Built in setup() once it is known whether the
// flash partition is there; both live in static storage (the store is ~100 KB).
Core* core = nullptr;
QueueHandle_t cmd_queue;

volatile bool imu_irq = false;
bool imu_ok = false;

// Sensor configuration currently applied.
uint16_t odr_hz = kDefaultOdrHz;
uint8_t acc_range_g = kDefaultAccRangeG;
uint16_t gyro_range_dps = kDefaultGyroRangeDps;

// Sample timing (reset by `start`); the run state itself is in `core`.
uint64_t time_us = 0;  // esp_timer time of the read that produced the newest sample index
uint64_t prev_read_us = 0;  // FIFO snapshot time of the previous read (or start flush)

uint32_t last_poll_ms = 0;
uint32_t last_frame_ms = 0;  // millis() when frames last arrived (or the stream started/resumed)
uint32_t last_send_ms = 0;
uint32_t last_status_ms = 0;
uint32_t last_imu_retry_ms = 0;
uint32_t last_adv_check_ms = 0;
// millis() when the loop last saw a client (connected, or the disconnect
// itself): the abandon timer runs from here.
uint32_t last_client_ms = 0;
bool status_due = false;
uint16_t battery_mv = 0;  // latest raw reading, reported in the status
pk::LowBattery low_battery(kLowBatteryMv, kLowBatteryClearMv);

// Builds the store (on `dev`, or RAM only when null) and the core over it.
void build_core(pk::FlashDev* dev) {
  static Store store(dev, kHistorySamples);
  static Core c(store);
  core = &c;
}

void IRAM_ATTR on_imu_int1() { imu_irq = true; }

// Runs on the NimBLE host task: only hand the command to the loop.
void on_command(const pk::Command& c) { xQueueSend(cmd_queue, &c, 0); }

bool init_imu() {
  if (!imu.begin(Wire, kBmi160Addr) && !imu.begin(Wire, kBmi160AltAddr)) return false;
  if (!imu.configure(odr_hz, acc_range_g, gyro_range_dps)) return false;
  Serial.printf("[imu] config %u Hz, +-%u g, +-%u dps, watermark %u frames\n", odr_hz,
                acc_range_g, gyro_range_dps, kFifoWatermarkFrames);
  return true;
}

void start_stream() {
  if (!imu_ok) {
    Serial.println("[cmd] start ignored: IMU not available");
    return;
  }
  imu.flush_fifo();
  prev_read_us = static_cast<uint64_t>(esp_timer_get_time());
  time_us = 0;
  imu_irq = false;
  uint32_t run_id = esp_random();
  core->start(run_id != 0 ? run_id : 1);  // 0 means "no run since boot"
  last_poll_ms = last_send_ms = last_frame_ms = millis();
  Serial.println("[cmd] start");
}

void apply_config(const pk::Command& c) {
  // A run must not mix configurations: stop streaming; the client sends
  // `start` again, which begins a new run from index 0.
  core->stop();
  if (imu.configure(c.odr_hz, c.acc_range_g, c.gyro_range_dps)) {
    odr_hz = c.odr_hz;
    acc_range_g = c.acc_range_g;
    gyro_range_dps = c.gyro_range_dps;
    Serial.printf("[cmd] config %u Hz, +-%u g, +-%u dps\n", odr_hz, acc_range_g, gyro_range_dps);
  } else {
    Serial.println("[cmd] set_config failed; restoring previous config");
    imu_ok = imu.configure(odr_hz, acc_range_g, gyro_range_dps);
  }
}

void process_commands() {
  pk::Command c;
  while (xQueueReceive(cmd_queue, &c, 0) == pdTRUE) {
    switch (c.op) {
      case pk::Op::Start:
        start_stream();
        break;
      case pk::Op::Stop:
        core->stop();
        Serial.println("[cmd] stop");
        break;
      case pk::Op::Resume: {
        bool ok = core->resume(c.next_index);
        Serial.printf("[cmd] resume from %u: %s\n", static_cast<unsigned>(c.next_index),
                      ok ? "sending" : "ignored, not streaming");
        break;
      }
      case pk::Op::SetConfig:
        apply_config(c);
        break;
      case pk::Op::Ping:
        break;
      case pk::Op::Invalid:
      default:
        Serial.println("[cmd] invalid command rejected");
        break;
    }
    status_due = true;  // status follows every command
  }
}

void read_imu() {
  static pk::Sample frames[Bmi160::kMaxFifoFrames + 1];
  size_t n = imu.read_frames(frames, Bmi160::kMaxFifoFrames + 1);
  uint64_t t_read = imu.last_read_time_us();
  uint32_t lost = 0;
  if (imu.last_read_lost_data()) {
    // Frames lost inside the BMI160 (overflow discards the oldest; an I2C
    // error flushes everything) precede the frames just read. Skip their
    // indices so the gap is explicit in first_index and index <-> time_us
    // stays aligned for the rest of the run.
    lost = pk::estimate_lost_frames(prev_read_us, t_read, odr_hz, n);
    core->skip(lost);
    Serial.printf("[imu] FIFO loss: ~%u frames skipped\n", static_cast<unsigned>(lost));
  }
  // The time anchor moves only when this read accounted for frames: a read
  // that failed before sampling the FIFO leaves t_read at an older value.
  if (n > 0 || lost > 0) prev_read_us = t_read;
  core->add(frames, n);
  if (n > 0 || lost > 0) time_us = t_read;

  if (n > 0) {
    last_frame_ms = millis();
  } else if (millis() - last_frame_ms >= kImuStallMs) {
    // No frames although the sensor should produce odr_hz of them a second:
    // it lost power for a moment (and came back with reset defaults) or the
    // bus is not answering. Hand over to the 1 Hz init retry in loop(); the
    // stream carries on in the same run when that succeeds.
    imu_ok = false;
    Serial.println("[imu] no data while streaming: re-initialising the sensor");
  }
}

// Called when the sensor was re-initialised in the middle of a stream. The
// init flushed the FIFO, so every frame since the last accounted read is
// lost: skip those indices (sized from the elapsed time, like any FIFO loss)
// so the gap is explicit and index <-> time_us stays aligned.
void resume_stream_after_reinit() {
  uint64_t t = static_cast<uint64_t>(esp_timer_get_time());
  uint32_t lost = pk::estimate_lost_frames(prev_read_us, t, odr_hz, 0);
  core->skip(lost);
  prev_read_us = t;
  time_us = t;
  last_frame_ms = millis();
  Serial.printf("[imu] stream resumed: ~%u frames skipped\n", static_cast<unsigned>(lost));
}

// Sends what the core has ready, oldest first. The core holds back a short
// packet until kSendMaxAgeMs have passed since the last one went out.
void send_packets(uint32_t now) {
  if (!ble.connected()) return;
  uint8_t pkt[pk::kImuHeader + pk::kMaxSamples * pk::kSampleBytes];
  for (int k = 0; k < kMaxPacketsPerLoop; ++k) {
    size_t len = core->next_packet(pkt, ble.max_samples(), now - last_send_ms >= kSendMaxAgeMs);
    if (len == 0) break;
    if (!ble.send_imu(pkt, len)) break;  // congested: samples stay held, retry later
    core->packet_sent();
    last_send_ms = now;
  }
}

void send_status() {
  battery_mv = read_battery_mv();
  low_battery.update(battery_mv);
  pk::StatusFields f{};
  f.flags = static_cast<uint8_t>((core->streaming() ? 1 : 0) | (low_battery.low() ? 2 : 0));
  f.battery_mv = battery_mv;
  f.odr_hz = odr_hz;
  f.acc_range_g = acc_range_g;
  f.gyro_range_dps = gyro_range_dps;
  f.temp_raw = imu_ok ? imu.read_temp_raw() : static_cast<int16_t>(0x8000);
  f.dropped = core->dropped();
  f.sample_index = core->sample_index();
  f.time_us = time_us;
  uint8_t buf[pk::kStatusLen];
  pk::encode_status(buf, f);
  ble.send_status(buf, sizeof(buf));
  uint8_t buffer[pk::kBufferLen];
  pk::encode_buffer(buffer, core->buffer_fields());
  ble.send_buffer(buffer, sizeof(buffer));
}

}  // namespace

void setup() {
  Serial.begin(115200);
  delay(500);  // give USB CDC a moment so the boot log is visible
  Serial.println("\n[boot] Power Kettle");

  board_begin();
  if (flash.begin()) {
    build_core(&flash);
    Serial.printf("[flash] pkring: %u sectors\n", static_cast<unsigned>(kFlashSectors));
  } else {
    build_core(nullptr);
    Serial.println("[flash] no pkring partition: RAM buffer only (reflash the full image)");
  }
  cmd_queue = xQueueCreate(8, sizeof(pk::Command));

  Wire.begin(kPinSda, kPinScl, kI2cClockHz);
  imu_ok = init_imu();
  if (!imu_ok) Serial.println("[imu] init failed; retrying every second");

  // Pull-down: INT1 is driven push-pull by the sensor; if the wire is missing
  // the pin must not float (the 25 ms poll alone is enough to keep up).
  pinMode(kPinImuInt1, INPUT_PULLDOWN);
  attachInterrupt(digitalPinToInterrupt(kPinImuInt1), on_imu_int1, RISING);

  ble.begin(on_command);
  Serial.printf("[boot] free heap %u\n", static_cast<unsigned>(ESP.getFreeHeap()));
  battery_mv = read_battery_mv();
  low_battery.update(battery_mv);
  Serial.printf("[boot] battery %u mV\n", battery_mv);
}

void loop() {
  uint32_t now = millis();

  // The slide switch is the only power control: nothing here sleeps or stops
  // advertising on its own; a stream stops on its own only after kAbandonMs
  // without a client.
  process_commands();

  // Advertising is restarted by BleLink's disconnect callback. A stream keeps
  // sampling into the store; nothing is sent until the client asks with
  // `resume` (or `start`).
  if (ble.take_disconnected()) {
    core->link_lost();
    last_client_ms = now;
    if (core->streaming()) Serial.println("[ble] link lost: stream continues into the buffer");
  }
  // Updated on every connected pass too, so a disconnect that lands between
  // the check above and this one cannot meet a stale time.
  if (ble.connected()) last_client_ms = now;
  if (core->streaming() && !ble.connected() && now - last_client_ms >= kAbandonMs) {
    core->stop();
    Serial.println("[ble] no client for 30 min: stream stopped");
  }

  if (!imu_ok && now - last_imu_retry_ms >= 1000) {
    last_imu_retry_ms = now;
    imu_ok = init_imu();
    if (imu_ok && core->streaming()) resume_stream_after_reinit();
  }

  if (core->streaming()) {
    if (imu_ok && (imu_irq || now - last_poll_ms >= kFifoPollMs)) {
      imu_irq = false;
      last_poll_ms = now;
      read_imu();
      // The FIFO was just emptied, so a sector erase has its whole ~200 ms.
      core->service();
    }
    send_packets(now);
  } else {
    imu_irq = false;
  }

  if (status_due || now - last_status_ms >= kStatusPeriodMs) {
    status_due = false;
    last_status_ms = now;
    send_status();
  }

  if (now - last_adv_check_ms >= kAdvCheckPeriodMs) {
    last_adv_check_ms = now;
    ble.keep_advertising();
  }

  if (low_battery.low()) {
    led_set(LedMode::LowBattery);
  } else {
    led_set(ble.connected() ? LedMode::Connected : LedMode::Advertising);
  }

  delay(1);  // let the idle task and lower-priority tasks run
}
