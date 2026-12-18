#pragma once
#include <cstddef>
#include <cstdint>

// Board wiring (ESP32-C3 SuperMini + BMI160 breakout).
// GPIO2/8/9 are strapping pins: only the on-board LED (GPIO8) uses one.
constexpr int kPinSda = 6;
constexpr int kPinScl = 7;
constexpr int kPinImuInt1 = 3;
constexpr int kPinBattery = 4;  // ADC via 2 x 100 kOhm divider (Vbat / 2)
constexpr int kPinLed = 8;      // on-board LED, active low

constexpr uint32_t kI2cClockHz = 400000;
// The BMI160 answers at 0x68 with SAO/SDO low and at 0x69 with it high. The
// build ties it low, but both are tried so either wiring works.
constexpr uint8_t kBmi160Addr = 0x68;
constexpr uint8_t kBmi160AltAddr = 0x69;

// Default sensor configuration.
constexpr uint16_t kDefaultOdrHz = 400;
constexpr uint8_t kDefaultAccRangeG = 16;
constexpr uint16_t kDefaultGyroRangeDps = 2000;
constexpr uint8_t kFifoWatermarkFrames = 20;

// Main loop timing / buffering.
// Sample store: RAM ring (20 s at 400 Hz), index runs, flash ring in the
// `pkring` partition (672 sectors x 340 samples, 9.5 min), and how many sent
// samples stay held for `resume` (10 s).
constexpr size_t kRamSamples = 8000;
constexpr size_t kSegments = 16;
constexpr size_t kFlashSectors = 672;
constexpr size_t kSectorSamples = 340;
constexpr size_t kHistorySamples = 4000;
// A stream left waiting for `resume` this long is stopped (flash is not written forever).
constexpr uint32_t kAbandonMs = 30 * 60 * 1000;
constexpr uint32_t kFifoPollMs = 25;         // fallback when INT1 edge is missed
// Streaming but not one frame for this long (200 are due at 400 Hz): the
// sensor was reset or the bus is down, so it is re-initialised.
constexpr uint32_t kImuStallMs = 500;
constexpr uint32_t kSendMaxAgeMs = 50;       // flush a partial packet after this
constexpr int kMaxPacketsPerLoop = 8;
constexpr uint32_t kStatusPeriodMs = 1000;
constexpr uint32_t kAdvCheckPeriodMs = 1000;  // how often loop() checks the box is still discoverable
// Low-battery warning (status flag + fast blink): on when the smoothed
// battery voltage falls below kLowBatteryMv, off again at kLowBatteryClearMv.
constexpr uint16_t kLowBatteryMv = 3500;
constexpr uint16_t kLowBatteryClearMv = 3600;

// BLE.
constexpr const char* kDeviceName = "PowerKettle";
constexpr uint16_t kPreferredMtu = 247;
#define PK_UUID(n) "f3a1000" #n "-6c1e-4b8e-9d2a-5e7c0b4a1d00"
constexpr const char* kUuidService = PK_UUID(1);
constexpr const char* kUuidImuStream = PK_UUID(2);
constexpr const char* kUuidControl = PK_UUID(3);
constexpr const char* kUuidStatus = PK_UUID(4);
constexpr const char* kUuidBuffer = PK_UUID(5);
#undef PK_UUID
