#pragma once
#include <cstdint>
#include <cstring>
#include <memory>
#include <string>

#include "box_core.h"
#include "fake_flash.h"
#include "proto.h"
#include "sample_store.h"

// Random operations on a BoxCore with a model phone on the other side, to check the
// accounting: every packet that arrives is in order with the right samples, and at the
// end, after a full catch-up, every sample index was either received or counted in
// `dropped`, exactly once.
//
// The link fails the way a real one does: the box goes on sending for a few packets
// that never arrive ("in the air") before it sees the drop. The phone then asks
// `resume` at the index it needs, sometimes twice. The store remembers K runs of sent
// samples it gave up, so at most K packets are in the air before a drop.
namespace accounting {

using namespace pk;

struct Rng {
  uint32_t state;
  uint32_t next() {
    state = state * 1664525u + 1013904223u;
    return state >> 8;
  }
};

inline Sample sample_for(uint32_t i) {
  Sample s;
  for (int k = 0; k < 6; ++k) s.v[k] = static_cast<int16_t>((i * 7 + k) % 30000);
  return s;
}

// A FakeFlash whose erases and writes fail `fail_pct` times in a hundred, and always in
// the sectors set bad. Reads work.
template <size_t S, size_t C>
struct FailingFlash : FakeFlash<S, C> {
  Rng* rng = nullptr;
  uint32_t fail_pct = 0;
  bool erase(size_t sector) override {
    if (rng->next() % 100 < fail_pct) return false;
    return FakeFlash<S, C>::erase(sector);
  }
  bool write(size_t sector, const Sample* s, size_t count) override {
    if (rng->next() % 100 < fail_pct) return false;
    return FakeFlash<S, C>::write(sector, s, count);
  }
};

// Runs `ops` random operations on a store of the given shape. Returns an empty string,
// or what went wrong.
template <size_t N, size_t K, size_t S, size_t C>
std::string run(uint32_t seed, size_t history, uint32_t fail_pct, bool with_flash, long ops,
                size_t bad_sectors = 0) {
  using Store = SampleStore<N, K, S, C>;
  Rng rng{seed};
  auto flash = std::make_unique<FailingFlash<S, C>>();
  flash->rng = &rng;
  flash->fail_pct = fail_pct;
  for (size_t i = 0; i < bad_sectors; ++i) (i % 2 == 0 ? flash->bad_erase : flash->bad_write)[1 + i] = true;
  auto store = std::make_unique<Store>(with_flash ? flash.get() : nullptr, history);
  BoxCore<Store> core(*store);
  core.start(1);

  uint32_t phone_next = 0;  // the next index the phone needs
  uint64_t received = 0;
  bool link_up = true;      // as the box sees it
  bool air_dead = false;    // packets no longer arrive, the box does not know yet
  uint32_t air_left = 0;    // packets the box still sends into the dead air
  std::string error;
  uint8_t out[kImuHeader + kMaxSamples * kSampleBytes];

  auto fail = [&](const std::string& what) {
    if (error.empty()) error = "seed " + std::to_string(seed) + ": " + what;
  };
  auto drop = [&]() {
    core.link_lost();
    link_up = false;
    air_dead = false;
  };
  // The box sends one packet if it has one; false when it has none.
  auto send = [&](size_t max, bool partial) {
    size_t len = core.next_packet(out, max, partial);
    if (len == 0) return false;
    core.packet_sent();
    uint32_t first = detail::get_u32(out + 2);
    uint32_t n = out[6];
    if (air_dead) {
      if (--air_left == 0) drop();
      return true;
    }
    if (first < phone_next) {
      fail("packet from " + std::to_string(first) + ", the phone has up to " +
           std::to_string(phone_next));
    }
    for (uint32_t i = 0; i < n; ++i) {
      Sample expect = sample_for(first + i);
      if (std::memcmp(out + kImuHeader + i * kSampleBytes, expect.v, kSampleBytes) != 0)
        fail("sample " + std::to_string(first + i) + " has the wrong content");
    }
    received += n;
    phone_next = first + n;
    return true;
  };
  auto add = [&](uint32_t n) {
    for (uint32_t i = 0; i < n; ++i) {
      Sample s = sample_for(core.sample_index());
      core.add(&s, 1);
    }
  };
  auto resume = [&]() {
    core.resume(phone_next);
    if (rng.next() % 4 == 0) core.resume(phone_next);
    link_up = true;
  };

  for (long op = 0; op < ops && error.empty(); ++op) {
    uint32_t r = rng.next() % 100;
    if (r < 45) {
      add(1 + rng.next() % 12);
    } else if (r < 78) {
      uint32_t packets = 1 + rng.next() % 3;
      for (uint32_t i = 0; i < packets && link_up; ++i) {
        uint32_t max = 1 + rng.next() % 5;
        if (!send(max, rng.next() % 2 != 0)) break;
      }
    } else if (r < 83) {
      core.service();
    } else if (r < 87) {
      core.skip(1 + rng.next() % 4);
    } else if (r < 92) {
      if (link_up && !air_dead) {
        air_left = rng.next() % (K + 1);  // 0: the box sees the drop at once
        air_dead = true;
        if (air_left == 0) drop();
      } else if (link_up) {
        drop();  // the box notices before it has sent all of them
      }
    } else {
      if (!link_up) resume();
    }
    if (core.buffer_fields().backlog > core.sample_index()) fail("backlog above the sample index");
  }

  // Full catch-up: the phone comes back, asks from what it needs, and the box sends
  // everything it holds.
  if (link_up) drop();
  resume();
  long sends = 0;
  while (error.empty() && send(5, true)) {
    if (++sends > 100000) fail("the catch-up does not end");
  }
  if (core.buffer_fields().backlog != 0) fail("backlog left after the catch-up");
  uint64_t produced = core.sample_index();
  if (received + core.dropped() != produced) {
    fail("received " + std::to_string(received) + " + dropped " + std::to_string(core.dropped()) +
         " != produced " + std::to_string(produced));
  }
  return error;
}

// Every store shape on `seeds` seeds; the first failure, or an empty string.
inline std::string run_all(uint32_t seeds, long ops) {
  for (uint32_t seed = 1; seed <= seeds; ++seed) {
    std::string e;
    auto check = [&](const char* shape, const std::string& result) {
      if (e.empty() && !result.empty()) e = std::string(shape) + ", " + result;
    };
    check("16/4/6/8 history 6", run<16, 4, 6, 8>(seed, 6, 0, true, ops));
    check("8/4/4/4 history 3", run<8, 4, 4, 4>(seed, 3, 0, true, ops));
    check("8/2/4/4 history 3", run<8, 2, 4, 4>(seed, 3, 0, true, ops));
    check("32/3/5/7 history 16", run<32, 3, 5, 7>(seed, 16, 0, true, ops));
    check("8/4/4/4 history 0", run<8, 4, 4, 4>(seed, 0, 0, true, ops));
    check("16/4/6/8 no flash", run<16, 4, 6, 8>(seed, 6, 0, false, ops));
    check("8/2/4/4 no flash", run<8, 2, 4, 4>(seed, 3, 0, false, ops));
    check("16/4/6/8 history 6, flash failing", run<16, 4, 6, 8>(seed, 6, 10, true, ops));
    check("8/3/4/4 history 3, flash failing", run<8, 3, 4, 4>(seed, 3, 10, true, ops));
    check("8/2/4/4 history 7, flash failing", run<8, 2, 4, 4>(seed, 7, 25, true, ops));
    check("16/4/6/8 history 6, one bad sector", run<16, 4, 6, 8>(seed, 6, 0, true, ops, 1));
    check("8/3/8/4 history 3, three bad sectors", run<8, 3, 8, 4>(seed, 3, 0, true, ops, 3));
    check("8/2/4/4 history 7, no good sector but one", run<8, 2, 4, 4>(seed, 7, 5, true, ops, 3));
    if (!e.empty()) return e;
  }
  return "";
}

}  // namespace accounting
