#pragma once
#include <cstdint>

namespace pk {

// Low-battery decision with smoothing and hysteresis.
//
// One ADC reading jitters by tens of mV and dips while the radio transmits,
// so comparing every reading with a single threshold makes the warning
// flicker near it. update() takes one reading (about once a second), keeps an
// exponential moving average (new reading weighs 1/4) and switches the
// warning on when the average is below `low_mv`; it goes off again only when
// the average is back at or above `clear_mv`.
class LowBattery {
 public:
  constexpr LowBattery(uint16_t low_mv, uint16_t clear_mv)
      : low_mv_(low_mv), clear_mv_(clear_mv) {}

  // Feeds one reading and returns the new state. The first reading seeds the
  // average, so a flat battery is reported at once after boot.
  bool update(uint16_t mv) {
    int32_t x = static_cast<int32_t>(mv) * 16;  // average kept in 1/16 mV
    if (!seeded_) {
      acc_ = x;
      seeded_ = true;
    } else {
      acc_ += (x - acc_) / 4;
    }
    uint16_t avg = average_mv();
    if (avg < low_mv_) {
      low_ = true;
    } else if (avg >= clear_mv_) {
      low_ = false;
    }
    return low_;
  }

  bool low() const { return low_; }
  uint16_t average_mv() const { return static_cast<uint16_t>((acc_ + 8) / 16); }

 private:
  uint16_t low_mv_;
  uint16_t clear_mv_;
  int32_t acc_ = 0;
  bool seeded_ = false;
  bool low_ = false;
};

}  // namespace pk
