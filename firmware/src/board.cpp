#include "board.h"

#include <Arduino.h>
#include <esp_sleep.h>

#include "config.h"

void board_begin() {
  pinMode(kPinLed, OUTPUT);
  digitalWrite(kPinLed, HIGH);  // active low: off
  pinMode(kPinStatusLed, OUTPUT);
  digitalWrite(kPinStatusLed, LOW);
  pinMode(kPinButton, INPUT_PULLUP);
  pinMode(kPinBootButton, INPUT_PULLUP);
  // 11 dB attenuation (the Arduino default) covers the ~2.1 V divider output
  // of a full 4.2 V cell; set explicitly so it does not depend on the core.
  analogSetPinAttenuation(kPinBattery, ADC_11db);
}

uint16_t read_battery_mv() {
  uint32_t sum = 0;
  for (int i = 0; i < 16; ++i) sum += analogReadMilliVolts(kPinBattery);
  return static_cast<uint16_t>((sum / 16) * 2);
}

void led_set(LedMode mode) {
  bool on;
  switch (mode) {
    case LedMode::Connected:
      on = true;
      break;
    case LedMode::LowBattery:
      on = (millis() % 200) < 100;  // 5 Hz
      break;
    case LedMode::Advertising:
    default:
      on = (millis() % 1000) < 500;  // 1 Hz
      break;
  }
  digitalWrite(kPinLed, on ? LOW : HIGH);
  digitalWrite(kPinStatusLed, on ? HIGH : LOW);
}

void led_off() {
  digitalWrite(kPinLed, HIGH);
  digitalWrite(kPinStatusLed, LOW);
}

bool button_pressed() {
  return digitalRead(kPinButton) == LOW || digitalRead(kPinBootButton) == LOW;
}

void power_off() {
  led_off();
  // The wake-up is level triggered (button low), so sleeping while the button
  // is still down would wake the chip again at once.
  uint32_t released_ms = millis();
  while (millis() - released_ms < 50) {
    if (button_pressed()) released_ms = millis();
    delay(5);
  }
  Serial.println("[power] sleeping; press the button to wake");
  Serial.flush();
  // Keeps the button's pull-up alive in deep sleep (the IDF enables the
  // internal pull-up for a low-level wake pin).
  esp_deep_sleep_enable_gpio_wakeup(1ULL << kPinButton, ESP_GPIO_WAKEUP_GPIO_LOW);
  esp_deep_sleep_start();
  for (;;) {
  }
}
