#pragma once
#include <cstdint>
#include <string>
#include <vector>

#include "box_core.h"
#include "fake_flash.h"
#include "proto.h"
#include "sample_store.h"

// Runs a fixed scenario and 600 generated operations on a fresh BoxCore and returns one
// line per operation, "op args | result", each ending in '\n'. The Kotlin port replays
// the same lines. After a change to the rules, refill the committed file from the
// firmware directory: `pio test -e native -f test_core` (builds the program; the trace
// test fails), then `PK_TRACE_FILL=1 .pio/build/native/program > test/test_core/box_trace.inc`.
namespace trace {

using namespace pk;

using TStore = SampleStore<16, 4, 6, 8>;
using TCore = BoxCore<TStore>;

class Runner {
 public:
  Runner() : store_(&flash_, 6), core_(store_) {}

  const std::string& text() const { return text_; }
  uint32_t sample_index() const { return core_.sample_index(); }

  void start(uint32_t r) {
    core_.start(r);
    line("start " + num(r), "-");
  }
  void stop() {
    core_.stop();
    line("stop", "-");
  }
  void lost() {
    core_.link_lost();
    line("lost", "-");
  }
  void resume(uint32_t i) {
    bool ok = core_.resume(i);
    line("resume " + num(i), std::string(ok ? "1" : "0") + " " + num(core_.dropped()));
  }
  void skip(uint32_t n) {
    core_.skip(n);
    line("skip " + num(n), "-");
  }
  void add(uint32_t n) {
    for (uint32_t k = 0; k < n; ++k) {
      uint32_t i = core_.sample_index();
      Sample s;
      for (uint32_t j = 0; j < 6; ++j) s.v[j] = static_cast<int16_t>((i * 6 + j) % 32768);
      core_.add(&s, 1);
    }
    line("add " + num(n), "-");
  }
  void pkt(uint32_t m, uint32_t p) { packet("pkt ", m, p, true); }
  void peek(uint32_t m, uint32_t p) { packet("peek ", m, p, false); }
  void service() { line("service", core_.service() ? "1" : "0"); }
  void buf() {
    BufferFields f = core_.buffer_fields();
    line("buf", num(f.flags) + " " + num(f.run_id) + " " + num(f.oldest_index) + " " +
                    num(f.backlog));
  }
  void stat() {
    line("stat", std::string(core_.streaming() ? "1" : "0") + " " + num(core_.sample_index()) +
                     " " + num(core_.dropped()));
  }

 private:
  static std::string num(uint32_t v) { return std::to_string(v); }

  void line(const std::string& op, const std::string& result) {
    text_ += op + " | " + result + "\n";
  }

  void packet(const char* name, uint32_t m, uint32_t p, bool send) {
    uint8_t out[kImuHeader + kMaxSamples * kSampleBytes];
    size_t len = core_.next_packet(out, m, p != 0);
    std::string op = std::string(name) + num(m) + " " + num(p);
    if (len == 0) {
      line(op, "-");
      return;
    }
    uint32_t seq = out[0] | (out[1] << 8);
    uint32_t first = static_cast<uint32_t>(out[2]) | (static_cast<uint32_t>(out[3]) << 8) |
                     (static_cast<uint32_t>(out[4]) << 16) | (static_cast<uint32_t>(out[5]) << 24);
    uint32_t n = out[6];
    uint32_t flags = out[7];
    uint32_t sum = 0;
    for (size_t k = 0; k < n * 6; ++k) {
      size_t pos = kImuHeader + k * 2;
      sum += static_cast<uint32_t>(out[pos] | (out[pos + 1] << 8));
    }
    if (send) core_.packet_sent();
    line(op, num(seq) + " " + num(first) + " " + num(n) + " " + num(flags) + " " + num(sum));
  }

  FakeFlash<6, 8> flash_;
  TStore store_;
  TCore core_;
  std::string text_;
};

// The operation lines only (the committed file wraps them in a raw string literal).
inline std::string run_trace() {
  Runner r;
  auto tail = [&]() {
    r.buf();
    r.stat();
  };
  auto rep = [&](int times, auto op) {
    for (int i = 0; i < times; ++i) {
      op();
      tail();
    }
  };

  r.resume(0); tail();
  r.start(7); tail();
  r.add(5); tail();
  r.pkt(3, 0); tail();
  r.pkt(3, 0); tail();
  r.pkt(3, 1); tail();
  r.add(30); tail();
  r.service(); tail();
  rep(3, [&] { r.pkt(5, 1); });
  r.lost(); tail();
  r.add(60); tail();
  r.pkt(5, 1); tail();
  r.resume(30); tail();
  rep(30, [&] { r.pkt(5, 1); });
  for (int i = 0; i < 5; ++i) {
    r.add(4); tail();
    r.pkt(5, 1); tail();
  }
  r.resume(105); tail();
  rep(4, [&] { r.pkt(5, 1); });
  r.skip(3); tail();
  r.add(4); tail();
  rep(2, [&] { r.pkt(5, 1); });
  r.resume(100000); tail();
  r.add(1); tail();
  r.pkt(5, 1); tail();
  r.stop(); tail();
  r.add(3); tail();
  r.resume(0); tail();
  r.start(9); tail();
  r.add(2); tail();
  r.peek(5, 1); tail();
  r.peek(5, 1); tail();
  r.pkt(5, 1); tail();
  // Sent samples are given up, then asked for again: counted once.
  r.add(40); tail();
  rep(8, [&] { r.pkt(5, 1); });
  r.add(2); tail();
  r.resume(20); tail();
  r.resume(20); tail();
  r.pkt(5, 1); tail();
  r.resume(10); tail();
  r.pkt(5, 1); tail();

  uint32_t lcg = 12345;
  auto draw = [&]() {
    lcg = lcg * 1664525u + 1013904223u;
    return lcg >> 8;
  };
  for (int g = 1; g <= 600; ++g) {
    uint32_t rr = draw() % 100;
    if (rr < 40) {
      r.add(1 + draw() % 12);
    } else if (rr < 70) {
      uint32_t m = 1 + draw() % 5;
      uint32_t p = draw() % 2;
      r.pkt(m, p);
    } else if (rr < 75) {
      uint32_t m = 1 + draw() % 5;
      uint32_t p = draw() % 2;
      r.peek(m, p);
    } else if (rr < 80) {
      r.service();
    } else if (rr < 84) {
      r.lost();
    } else if (rr < 90) {
      uint32_t back = draw() % 40;
      uint32_t idx = r.sample_index() > back ? r.sample_index() - back : 0;
      bool further = draw() % 4 == 0;
      if (further) idx += draw() % 5;
      r.resume(idx);
    } else if (rr < 93) {
      r.skip(1 + draw() % 4);
    } else if (rr < 94) {
      r.stop();
    } else if (rr < 96) {
      r.start(1 + draw() % 1000);
    } else {
      r.buf();
    }
    if (g % 10 == 0) tail();
  }
  return r.text();
}

}  // namespace trace
