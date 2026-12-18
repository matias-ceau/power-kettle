#include <unity.h>

#include <cstdint>
#include <cstdlib>
#include <cstdio>
#include <cstring>
#include <string>

#include "accounting.h"
#include "box_core.h"
#include "fake_flash.h"
#include "proto.h"
#include "sample_store.h"
#include "trace.h"

using namespace pk;

using Store = SampleStore<8, 4, 4, 4>;
using Core = BoxCore<Store>;
static const size_t kHistory = 3;

void setUp() {}
void tearDown() {}

static Sample make_sample(uint32_t i) {
  Sample s;
  for (int k = 0; k < 6; ++k) s.v[k] = static_cast<int16_t>(i + k);
  return s;
}

// Adds n samples, each holding make_sample of its own index.
static void feed(Core& core, size_t n) {
  for (size_t i = 0; i < n; ++i) {
    Sample s = make_sample(core.sample_index());
    core.add(&s, 1);
  }
}

struct Packet {
  uint16_t seq;
  uint32_t first;
  uint8_t n;
  uint8_t flags;
};

static Packet decode(const uint8_t* p) {
  Packet r;
  r.seq = static_cast<uint16_t>(p[0] | (p[1] << 8));
  r.first = static_cast<uint32_t>(p[2]) | (static_cast<uint32_t>(p[3]) << 8) |
            (static_cast<uint32_t>(p[4]) << 16) | (static_cast<uint32_t>(p[5]) << 24);
  r.n = p[6];
  r.flags = p[7];
  return r;
}

// Checks the sample bytes of a packet against make_sample.
static void check_samples(const uint8_t* p, uint32_t first, size_t n) {
  uint8_t expect[kMaxSamples * kSampleBytes + kImuHeader];
  Sample s[kMaxSamples];
  for (size_t i = 0; i < n; ++i) s[i] = make_sample(first + i);
  encode_imu(expect, 0, 0, 0, s, n);
  TEST_ASSERT_EQUAL_MEMORY(expect + kImuHeader, p + kImuHeader, n * kSampleBytes);
}

// Builds a packet with allow_partial and sends it; returns it decoded (n 0 = none).
static Packet send(Core& core, size_t max) {
  uint8_t out[kImuHeader + kMaxSamples * kSampleBytes];
  size_t len = core.next_packet(out, max, true);
  Packet p{0, 0, 0, 0};
  if (len == 0) return p;
  p = decode(out);
  TEST_ASSERT_EQUAL_UINT32(kImuHeader + p.n * kSampleBytes, len);
  check_samples(out, p.first, p.n);
  core.packet_sent();
  return p;
}

void test_core_start_and_packets() {
  FakeFlash<4, 4> fake;
  Store st(&fake, kHistory);
  Core core(st);
  uint8_t out[kImuHeader + kMaxSamples * kSampleBytes];
  uint8_t again[sizeof(out)];
  TEST_ASSERT_FALSE(core.streaming());
  TEST_ASSERT_EQUAL_UINT32(0, core.run_id());
  Sample s = make_sample(0);
  core.add(&s, 1);
  TEST_ASSERT_EQUAL_UINT32(0, core.sample_index());

  core.start(7);
  feed(core, 5);
  TEST_ASSERT_EQUAL_UINT32(44, core.next_packet(out, 3, false));
  Packet p = decode(out);
  TEST_ASSERT_EQUAL_UINT16(0, p.seq);
  TEST_ASSERT_EQUAL_UINT32(0, p.first);
  TEST_ASSERT_EQUAL_UINT8(3, p.n);
  TEST_ASSERT_EQUAL_UINT8(0, p.flags);
  check_samples(out, 0, 3);
  TEST_ASSERT_EQUAL_UINT32(44, core.next_packet(again, 3, false));
  TEST_ASSERT_EQUAL_MEMORY(out, again, 44);

  core.packet_sent();
  TEST_ASSERT_EQUAL_UINT32(0, core.next_packet(out, 3, false));
  TEST_ASSERT_EQUAL_UINT32(32, core.next_packet(out, 3, true));
  p = decode(out);
  TEST_ASSERT_EQUAL_UINT16(1, p.seq);
  TEST_ASSERT_EQUAL_UINT32(3, p.first);
  TEST_ASSERT_EQUAL_UINT8(2, p.n);
  check_samples(out, 3, 2);
}

void test_core_link_lost_then_resume() {
  FakeFlash<4, 4> fake;
  Store st(&fake, kHistory);
  Core core(st);
  uint8_t out[kImuHeader + kMaxSamples * kSampleBytes];
  core.start(7);
  feed(core, 4);
  Packet p = send(core, 3);
  TEST_ASSERT_EQUAL_UINT8(3, p.n);
  core.link_lost();
  TEST_ASSERT_TRUE(core.waiting());
  TEST_ASSERT_EQUAL_UINT32(0, core.next_packet(out, 19, true));
  feed(core, 6);
  TEST_ASSERT_TRUE(core.resume(2));
  TEST_ASSERT_FALSE(core.waiting());
  p = send(core, 19);
  TEST_ASSERT_EQUAL_UINT32(2, p.first);
  TEST_ASSERT_EQUAL_UINT8(8, p.n);
  TEST_ASSERT_EQUAL_UINT16(1, p.seq);
}

void test_core_resume_clamps() {
  FakeFlash<4, 4> fake;
  Store st(&fake, kHistory);
  Core core(st);
  uint8_t out[kImuHeader + kMaxSamples * kSampleBytes];
  core.start(7);
  feed(core, 20);
  TEST_ASSERT_TRUE(core.resume(1000));
  TEST_ASSERT_EQUAL_UINT32(0, core.next_packet(out, 19, true));
  TEST_ASSERT_EQUAL_UINT32(0, core.buffer_fields().backlog);
  feed(core, 1);
  Packet p = send(core, 19);
  TEST_ASSERT_EQUAL_UINT32(20, p.first);
  TEST_ASSERT_EQUAL_UINT8(1, p.n);
  TEST_ASSERT_EQUAL_UINT32(13, core.buffer_fields().oldest_index);
  TEST_ASSERT_TRUE(core.resume(0));
  p = send(core, 19);
  TEST_ASSERT_EQUAL_UINT32(13, p.first);
  TEST_ASSERT_EQUAL_UINT8(8, p.n);
}

void test_core_resume_when_stopped() {
  FakeFlash<4, 4> fake;
  Store st(&fake, kHistory);
  Core core(st);
  TEST_ASSERT_FALSE(core.resume(5));
  core.start(7);
  core.stop();
  TEST_ASSERT_FALSE(core.resume(0));
  TEST_ASSERT_FALSE(core.streaming());
  TEST_ASSERT_EQUAL_UINT32(0, core.buffer_fields().backlog);
  TEST_ASSERT_EQUAL_UINT32(7, core.run_id());
}

void test_core_link_lost_twice_and_double_resume() {
  FakeFlash<4, 4> fake;
  Store st(&fake, kHistory);
  Core core(st);
  core.start(7);
  feed(core, 10);
  core.link_lost();
  TEST_ASSERT_TRUE(core.resume(0));
  Packet p = send(core, 4);
  TEST_ASSERT_EQUAL_UINT32(0, p.first);
  TEST_ASSERT_EQUAL_UINT8(4, p.n);
  TEST_ASSERT_EQUAL_UINT16(0, p.seq);
  core.link_lost();
  feed(core, 3);
  TEST_ASSERT_TRUE(core.resume(4));
  TEST_ASSERT_TRUE(core.resume(4));
  p = send(core, 4);
  TEST_ASSERT_EQUAL_UINT32(4, p.first);
  TEST_ASSERT_EQUAL_UINT8(4, p.n);
  TEST_ASSERT_EQUAL_UINT16(1, p.seq);
  p = send(core, 4);
  TEST_ASSERT_EQUAL_UINT32(8, p.first);
  TEST_ASSERT_EQUAL_UINT8(4, p.n);
  TEST_ASSERT_EQUAL_UINT16(2, p.seq);
  p = send(core, 4);
  TEST_ASSERT_EQUAL_UINT32(12, p.first);
  TEST_ASSERT_EQUAL_UINT8(1, p.n);
  TEST_ASSERT_EQUAL_UINT16(3, p.seq);
  p = send(core, 4);
  TEST_ASSERT_EQUAL_UINT8(0, p.n);
}

void test_core_skip_marks_loss() {
  FakeFlash<4, 4> fake;
  Store st(&fake, kHistory);
  Core core(st);
  core.start(7);
  feed(core, 2);
  core.skip(3);
  feed(core, 2);
  TEST_ASSERT_EQUAL_UINT32(7, core.sample_index());
  TEST_ASSERT_EQUAL_UINT32(3, core.dropped());
  Packet p = send(core, 19);
  TEST_ASSERT_EQUAL_UINT32(0, p.first);
  TEST_ASSERT_EQUAL_UINT8(2, p.n);
  TEST_ASSERT_EQUAL_UINT8(1, p.flags);
  p = send(core, 19);
  TEST_ASSERT_EQUAL_UINT32(5, p.first);
  TEST_ASSERT_EQUAL_UINT8(2, p.n);
  TEST_ASSERT_EQUAL_UINT8(0, p.flags);
}

void test_core_store_loss_counts() {
  Store st(nullptr, kHistory);
  Core core(st);
  core.start(7);
  feed(core, 9);
  TEST_ASSERT_EQUAL_UINT32(1, core.dropped());
  Packet p = send(core, 19);
  TEST_ASSERT_EQUAL_UINT8(1, p.flags);
  TEST_ASSERT_EQUAL_UINT32(1, p.first);
}

void test_core_restart_run() {
  FakeFlash<4, 4> fake;
  Store st(&fake, kHistory);
  Core core(st);
  core.start(7);
  feed(core, 5);
  send(core, 19);
  core.start(9);
  TEST_ASSERT_EQUAL_UINT32(9, core.run_id());
  TEST_ASSERT_EQUAL_UINT32(0, core.sample_index());
  TEST_ASSERT_EQUAL_UINT32(0, core.dropped());
  feed(core, 1);
  Packet p = send(core, 19);
  TEST_ASSERT_EQUAL_UINT16(0, p.seq);
  TEST_ASSERT_EQUAL_UINT32(0, p.first);
  TEST_ASSERT_EQUAL_UINT8(1, p.n);
}

void test_core_buffer_fields() {
  FakeFlash<4, 4> fake;
  Store st(&fake, kHistory);
  Core core(st);
  core.start(7);
  feed(core, 12);
  core.link_lost();
  BufferFields f = core.buffer_fields();
  TEST_ASSERT_EQUAL_UINT8(3, f.flags);
  TEST_ASSERT_EQUAL_UINT32(7, f.run_id);
  TEST_ASSERT_EQUAL_UINT32(0, f.oldest_index);
  TEST_ASSERT_EQUAL_UINT32(12, f.backlog);
  core.stop();
  f = core.buffer_fields();
  TEST_ASSERT_EQUAL_UINT8(0, f.flags);
  TEST_ASSERT_EQUAL_UINT32(0, f.backlog);
  TEST_ASSERT_EQUAL_UINT32(core.sample_index(), f.oldest_index);
}

// Packets the box counted as sent just before a drop never arrived ("in the air"):
// the phone has 0..7, the box sent up to 15. After a drop of `drop` samples the phone
// asks from 8 and must get every sample from there, none missing, none counted lost.
static void in_the_air_then_drop(size_t drop) {
  using S = SampleStore<16, 4, 8, 4>;
  FakeFlash<8, 4> fake;
  S st(&fake, 8);
  BoxCore<S> core(st);
  uint8_t out[kImuHeader + kMaxSamples * kSampleBytes];
  core.start(7);
  for (int k = 0; k < 4; ++k) {
    for (int i = 0; i < 4; ++i) {
      Sample s = make_sample(core.sample_index());
      core.add(&s, 1);
    }
    TEST_ASSERT_EQUAL_UINT32(kImuHeader + 4 * kSampleBytes, core.next_packet(out, 4, true));
    core.packet_sent();
  }
  core.link_lost();
  for (size_t i = 0; i < drop; ++i) {
    Sample s = make_sample(core.sample_index());
    core.add(&s, 1);
    if (i % 3 == 0) core.service();
  }
  TEST_ASSERT_TRUE(core.resume(8));
  uint32_t next = 8;
  for (;;) {
    size_t len = core.next_packet(out, 4, true);
    if (len == 0) break;
    Packet p = decode(out);
    TEST_ASSERT_EQUAL_UINT32(next, p.first);
    TEST_ASSERT_EQUAL_UINT8(0, p.flags);
    check_samples(out, p.first, p.n);
    core.packet_sent();
    next = p.first + p.n;
  }
  TEST_ASSERT_EQUAL_UINT32(16 + drop, next);
  TEST_ASSERT_EQUAL_UINT32(0, core.dropped());
}

void test_core_packets_in_the_air_survive_a_drop() {
  in_the_air_then_drop(4);   // everything still in the ring
  in_the_air_then_drop(9);   // the first sent sample has to leave the ring
  in_the_air_then_drop(17);  // just over a ring of new samples
  in_the_air_then_drop(28);
  in_the_air_then_drop(36);  // the flash ring nearly full
}

// The phone asks for samples the box sent and no longer holds: they are counted in
// `dropped` and the next packet carries the loss flag. Asking twice counts once.
void test_core_resume_below_what_is_held_is_counted() {
  Store st(nullptr, kHistory);
  Core core(st);
  core.start(7);
  feed(core, 8);
  send(core, 4);  // 0..3 arrive
  send(core, 4);  // 4..7 never arrive
  core.link_lost();
  feed(core, 12);  // 0..7 leave sent, 8..11 leave unsent
  TEST_ASSERT_EQUAL_UINT32(4, core.dropped());
  TEST_ASSERT_TRUE(core.resume(4));
  TEST_ASSERT_EQUAL_UINT32(8, core.dropped());
  TEST_ASSERT_TRUE(core.resume(4));
  TEST_ASSERT_EQUAL_UINT32(8, core.dropped());
  Packet p = send(core, 19);
  TEST_ASSERT_EQUAL_UINT32(12, p.first);
  TEST_ASSERT_EQUAL_UINT8(8, p.n);
  TEST_ASSERT_EQUAL_UINT8(1, p.flags);
  TEST_ASSERT_EQUAL_UINT32(20, core.sample_index());  // 12 arrived + 8 dropped
}

// See accounting.h: random operations, in-air losses and drops on ten store shapes.
void test_core_every_sample_is_received_or_counted() {
  std::string error = accounting::run_all(40, 2000);
  if (!error.empty()) TEST_FAIL_MESSAGE(error.c_str());
}

// The committed trace is a raw string starting with a newline after R"TRACE(.
static const char kCommittedTrace[] =
#include "box_trace.inc"
    ;

void test_trace_matches_committed_file() {
  std::string expect(kCommittedTrace);
  std::string got = "\n" + trace::run_trace();
  if (expect == got) return;
  size_t a = 0, b = 0;
  for (int line = 1;; ++line) {
    size_t ea = expect.find('\n', a), eb = got.find('\n', b);
    std::string la = expect.substr(a, ea == std::string::npos ? std::string::npos : ea - a);
    std::string lb = got.substr(b, eb == std::string::npos ? std::string::npos : eb - b);
    if (la != lb || ea == std::string::npos || eb == std::string::npos) {
      char msg[512];
      snprintf(msg, sizeof msg, "trace differs at line %d: committed \"%s\", got \"%s\"", line,
               la.c_str(), lb.c_str());
      TEST_FAIL_MESSAGE(msg);
    }
    a = ea + 1;
    b = eb + 1;
  }
}

int main(int, char**) {
  if (getenv("PK_TRACE_FILL") != nullptr) {
    printf("R\"TRACE(\n%s)TRACE\"\n", trace::run_trace().c_str());
    return 0;
  }
  UNITY_BEGIN();
  RUN_TEST(test_core_start_and_packets);
  RUN_TEST(test_core_link_lost_then_resume);
  RUN_TEST(test_core_resume_clamps);
  RUN_TEST(test_core_resume_when_stopped);
  RUN_TEST(test_core_link_lost_twice_and_double_resume);
  RUN_TEST(test_core_skip_marks_loss);
  RUN_TEST(test_core_store_loss_counts);
  RUN_TEST(test_core_restart_run);
  RUN_TEST(test_core_buffer_fields);
  RUN_TEST(test_core_packets_in_the_air_survive_a_drop);
  RUN_TEST(test_core_resume_below_what_is_held_is_counted);
  RUN_TEST(test_core_every_sample_is_received_or_counted);
  RUN_TEST(test_trace_matches_committed_file);
  return UNITY_END();
}
