#include <unity.h>

#include <cstdint>

#include "fake_flash.h"
#include "proto.h"
#include "sample_store.h"

using namespace pk;

using Store = SampleStore<8, 4, 4, 4>;
static const size_t kHistory = 3;

void setUp() {}
void tearDown() {}

static Sample make_sample(uint32_t i) {
  Sample s;
  for (int k = 0; k < 6; ++k) s.v[k] = static_cast<int16_t>(i + k);
  return s;
}

// Pushes indices a..b-1.
static void push_range(Store& st, uint32_t a, uint32_t b) {
  for (uint32_t i = a; i < b; ++i) st.push(i, make_sample(i));
}

struct Sent {
  uint32_t first;
  size_t n;
  bool at_end;
};

// peek then advance; the samples are checked against make_sample.
static Sent send(Store& st, size_t max) {
  Sample out[64];
  Sent r{0, 0, false};
  r.n = st.peek(out, max, &r.first, &r.at_end);
  for (size_t i = 0; i < r.n; ++i)
    TEST_ASSERT_EQUAL_INT16(static_cast<int16_t>(r.first + i), out[i].v[0]);
  if (r.n > 0) st.advance(r.first, r.n);
  return r;
}

void test_store_live() {
  Store st(nullptr, kHistory);
  push_range(st, 0, 5);
  Sent a = send(st, 3);
  TEST_ASSERT_EQUAL_UINT32(0, a.first);
  TEST_ASSERT_EQUAL_UINT32(3, a.n);
  TEST_ASSERT_FALSE(a.at_end);
  TEST_ASSERT_EQUAL_UINT32(2, st.backlog());
  Sent b = send(st, 19);
  TEST_ASSERT_EQUAL_UINT32(3, b.first);
  TEST_ASSERT_EQUAL_UINT32(2, b.n);
  TEST_ASSERT_TRUE(b.at_end);
  TEST_ASSERT_EQUAL_UINT32(0, st.oldest());
  TEST_ASSERT_EQUAL_UINT32(0, st.take_lost());
}

// Leaves the store holding 4..11, all sent.
static void fill_and_send(Store& st) {
  push_range(st, 0, 8);
  Sent a = send(st, 19);
  TEST_ASSERT_EQUAL_UINT32(0, a.first);
  TEST_ASSERT_EQUAL_UINT32(8, a.n);
  push_range(st, 8, 12);
}

void test_store_keeps_history_and_discards_sent() {
  Store st(nullptr, kHistory);
  fill_and_send(st);
  TEST_ASSERT_EQUAL_UINT32(4, st.oldest());
  TEST_ASSERT_EQUAL_UINT32(4, st.backlog());
  TEST_ASSERT_EQUAL_UINT32(0, st.take_lost());
  st.seek(5);
  TEST_ASSERT_EQUAL_UINT32(7, st.backlog());
  Sent a = send(st, 19);
  TEST_ASSERT_EQUAL_UINT32(5, a.first);
  TEST_ASSERT_EQUAL_UINT32(7, a.n);
}

void test_store_seek_before_oldest_and_past_newest() {
  Store st(nullptr, kHistory);
  fill_and_send(st);
  st.seek(1);
  TEST_ASSERT_EQUAL_UINT32(8, st.backlog());
  Sent a = send(st, 19);
  TEST_ASSERT_EQUAL_UINT32(4, a.first);
  TEST_ASSERT_EQUAL_UINT32(8, a.n);
  st.seek(500);
  TEST_ASSERT_EQUAL_UINT32(0, st.backlog());
  Sample out[19];
  uint32_t first;
  bool at_end;
  TEST_ASSERT_EQUAL_UINT32(0, st.peek(out, 19, &first, &at_end));
  st.push(12, make_sample(12));
  TEST_ASSERT_EQUAL_UINT32(0, st.peek(out, 19, &first, &at_end));
  TEST_ASSERT_EQUAL_UINT32(0, st.backlog());
}

void test_store_gap_in_ram() {
  Store st(nullptr, kHistory);
  uint32_t idx[] = {0, 1, 2, 10, 11};
  for (uint32_t i : idx) st.push(i, make_sample(i));
  Sent a = send(st, 19);
  TEST_ASSERT_EQUAL_UINT32(0, a.first);
  TEST_ASSERT_EQUAL_UINT32(3, a.n);
  TEST_ASSERT_FALSE(a.at_end);
  Sent b = send(st, 19);
  TEST_ASSERT_EQUAL_UINT32(10, b.first);
  TEST_ASSERT_EQUAL_UINT32(2, b.n);
  TEST_ASSERT_TRUE(b.at_end);
  st.seek(5);
  Sent c = send(st, 19);
  TEST_ASSERT_EQUAL_UINT32(10, c.first);
}

void test_store_runs_exhausted() {
  Store st(nullptr, kHistory);
  uint32_t idx[] = {0, 10, 20, 30, 40};
  for (uint32_t i : idx) st.push(i, make_sample(i));
  TEST_ASSERT_EQUAL_UINT32(1, st.take_lost());
  TEST_ASSERT_EQUAL_UINT32(10, st.oldest());
  TEST_ASSERT_EQUAL_UINT32(4, st.backlog());
  st.push(41, make_sample(41));
  TEST_ASSERT_EQUAL_UINT32(0, st.take_lost());
  TEST_ASSERT_EQUAL_UINT32(5, st.backlog());
}

void test_store_runs_exhausted_sent_run_costs_nothing() {
  Store st(nullptr, kHistory);
  uint32_t idx[] = {0, 1, 2, 10, 20, 30};
  for (uint32_t i : idx) st.push(i, make_sample(i));
  Sent a = send(st, 19);
  TEST_ASSERT_EQUAL_UINT32(0, a.first);
  TEST_ASSERT_EQUAL_UINT32(3, a.n);
  st.push(40, make_sample(40));
  TEST_ASSERT_EQUAL_UINT32(0, st.take_lost());
  TEST_ASSERT_EQUAL_UINT32(10, st.oldest());
  TEST_ASSERT_EQUAL_UINT32(4, st.backlog());
}

void test_store_recovers_after_many_gaps() {
  SampleStore<8, 2, 4, 4> st(nullptr, kHistory);
  for (uint32_t i = 0; i <= 6; ++i) st.push(i, make_sample(i));
  st.push(20, make_sample(20));
  for (uint32_t i = 100; i <= 109; ++i) st.push(i, make_sample(i));
  TEST_ASSERT_EQUAL_UINT32(10, st.take_lost());
  TEST_ASSERT_EQUAL_UINT32(102, st.oldest());
  TEST_ASSERT_EQUAL_UINT32(8, st.backlog());
  Sample out[19];
  uint32_t first;
  bool at_end;
  size_t n = st.peek(out, 19, &first, &at_end);
  TEST_ASSERT_EQUAL_UINT32(102, first);
  TEST_ASSERT_EQUAL_UINT32(8, n);
  TEST_ASSERT_TRUE(at_end);
}

void test_store_without_flash_counts_unsent_overflow() {
  Store st(nullptr, kHistory);
  push_range(st, 0, 9);
  TEST_ASSERT_EQUAL_UINT32(1, st.take_lost());
  TEST_ASSERT_EQUAL_UINT32(1, st.oldest());
  TEST_ASSERT_EQUAL_UINT32(8, st.backlog());
  Sent a = send(st, 19);
  TEST_ASSERT_EQUAL_UINT32(1, a.first);
}

void test_store_clear() {
  Store st(nullptr, kHistory);
  push_range(st, 0, 6);
  st.seek(3);
  st.clear();
  TEST_ASSERT_TRUE(st.empty());
  TEST_ASSERT_EQUAL_UINT32(0, st.cursor());
  TEST_ASSERT_EQUAL_UINT32(0, st.backlog());
  push_range(st, 0, 1);
  TEST_ASSERT_EQUAL_UINT32(0, st.oldest());
}

int main(int, char**) {
  UNITY_BEGIN();
  RUN_TEST(test_store_live);
  RUN_TEST(test_store_keeps_history_and_discards_sent);
  RUN_TEST(test_store_seek_before_oldest_and_past_newest);
  RUN_TEST(test_store_gap_in_ram);
  RUN_TEST(test_store_runs_exhausted);
  RUN_TEST(test_store_runs_exhausted_sent_run_costs_nothing);
  RUN_TEST(test_store_recovers_after_many_gaps);
  RUN_TEST(test_store_without_flash_counts_unsent_overflow);
  RUN_TEST(test_store_clear);
  return UNITY_END();
}
