#pragma once
#include <cstdint>

enum class LedMode { Advertising, Connected, LowBattery };

// Configures the LED pins, the buttons and the battery ADC. Call once from setup().
void board_begin();

// Battery voltage in mV: 16 x analogReadMilliVolts(GPIO4) averaged, x2 for
// the 1:2 divider. Takes ~1 ms; call at most a few times per second.
uint16_t read_battery_mv();

// Drives both LEDs (on-board and the indicator on the box) for `mode`: Advertising = 1 Hz slow blink, Connected = solid
// on, LowBattery = 5 Hz blink. Blinking is computed from millis(), so call
// this every loop iteration.
void led_set(LedMode mode);

// Both LEDs off.
void led_off();

// True while the power button or the on-board BOOT button is held down.
bool button_pressed();

// Switches the device "off": waits for the button to be released, then enters
// deep sleep. Only a press of the power button (or the on-board RST button)
// wakes it, and waking is a fresh boot. Does not return. The caller stops the
// sensor first. Nothing in the firmware calls this on a timer: the device
// sleeps only when asked.
[[noreturn]] void power_off();
