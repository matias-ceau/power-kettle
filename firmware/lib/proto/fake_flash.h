#pragma once
#include <cstddef>
#include <cstdint>

#include "sample_store.h"

namespace pk {

// In-memory FlashDev for desktop tests: S sectors of C samples. A sector must be
// erased between two writes. While `fail_next` is above zero, each call (of any
// kind) decrements it, returns false and changes nothing. A sector set in `bad_erase` or
// `bad_write` never takes that call.
template <size_t S, size_t C>
struct FakeFlash : FlashDev {
  size_t erases = 0;
  size_t writes = 0;
  size_t reads = 0;
  size_t last_written = 0;  // sector of the last successful write
  size_t fail_next = 0;
  bool bad_erase[S] = {};
  bool bad_write[S] = {};

  bool erase(size_t sector) override {
    if (fail()) return false;
    if (sector >= S || bad_erase[sector]) return false;
    used_[sector] = false;
    filled_[sector] = 0;
    ++erases;
    return true;
  }

  bool write(size_t sector, const Sample* s, size_t count) override {
    if (fail()) return false;
    if (sector >= S || count > C || used_[sector] || bad_write[sector]) return false;
    for (size_t i = 0; i < count; ++i) data_[sector][i] = s[i];
    filled_[sector] = count;
    used_[sector] = true;
    last_written = sector;
    ++writes;
    return true;
  }

  bool read(size_t sector, size_t offset, Sample* out, size_t count) override {
    if (fail()) return false;
    if (sector >= S || offset + count > filled_[sector]) return false;
    for (size_t i = 0; i < count; ++i) out[i] = data_[sector][offset + i];
    ++reads;
    return true;
  }

 private:
  bool fail() {
    if (fail_next == 0) return false;
    --fail_next;
    return true;
  }

  Sample data_[S][C];
  size_t filled_[S] = {};
  bool used_[S] = {};  // written since the last erase
};

}  // namespace pk
