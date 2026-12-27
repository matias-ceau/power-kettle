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
template <class St>
static void push_range(St& st, uint32_t a, uint32_t b) {
  for (uint32_t i = a; i < b; ++i) st.push(i, make_sample(i));
}

struct Sent {
  uint32_t first;
  size_t n;
  bool at_end;
};

// peek then advance; the samples are checked against make_sample.
template <class St>
static Sent send(St& st, size_t max) {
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

// Pushes the n indices of idx in order.
static void push_list(Store& st, const uint32_t* idx, size_t n) {
  for (size_t i = 0; i < n; ++i) st.push(idx[i], make_sample(idx[i]));
}

static void expect_sent(Store& st, size_t max, uint32_t first, size_t n) {
  Sent r = send(st, max);
  TEST_ASSERT_EQUAL_UINT32(first, r.first);
  TEST_ASSERT_EQUAL_UINT32(n, r.n);
}

void test_store_spills_to_flash() {
  FakeFlash<4, 4> fake;
  Store st(&fake, kHistory);
  push_range(st, 0, 12);
  TEST_ASSERT_EQUAL_UINT32(1, fake.erases);
  TEST_ASSERT_EQUAL_UINT32(1, fake.writes);
  TEST_ASSERT_TRUE(st.flash_active());
  TEST_ASSERT_EQUAL_UINT32(0, st.oldest());
  TEST_ASSERT_EQUAL_UINT32(12, st.backlog());
  TEST_ASSERT_EQUAL_UINT32(0, st.take_lost());
  TEST_ASSERT_TRUE(st.service());
  TEST_ASSERT_EQUAL_UINT32(2, fake.erases);
  TEST_ASSERT_FALSE(st.service());
  Sent a = send(st, 3);
  TEST_ASSERT_EQUAL_UINT32(0, a.first);
  TEST_ASSERT_EQUAL_UINT32(3, a.n);
  TEST_ASSERT_FALSE(a.at_end);
  expect_sent(st, 19, 3, 1);  // end of the sector
  Sent c = send(st, 19);
  TEST_ASSERT_EQUAL_UINT32(4, c.first);
  TEST_ASSERT_EQUAL_UINT32(8, c.n);
  TEST_ASSERT_TRUE(c.at_end);
}

void test_store_no_flash_when_keeping_up() {
  FakeFlash<4, 4> fake;
  Store st(&fake, kHistory);
  push_range(st, 0, 8);
  send(st, 19);
  for (uint32_t i = 8; i < 208; ++i) {
    st.push(i, make_sample(i));
    send(st, 19);
  }
  TEST_ASSERT_EQUAL_UINT32(0, fake.erases);
  TEST_ASSERT_EQUAL_UINT32(0, fake.writes);
  TEST_ASSERT_FALSE(st.flash_active());
}

void test_store_flash_keeps_history_until_ram_has_it() {
  FakeFlash<4, 4> fake;
  Store st(&fake, kHistory);
  push_range(st, 0, 12);
  expect_sent(st, 19, 0, 4);
  expect_sent(st, 2, 4, 2);  // cursor 6
  // 4 and 5 are sent, but without them the ring would hold fewer than 3 sent
  // samples, so they go to staging.
  push_range(st, 12, 14);
  TEST_ASSERT_TRUE(st.flash_active());
  TEST_ASSERT_EQUAL_UINT32(0, st.oldest());
  TEST_ASSERT_EQUAL_UINT32(8, st.backlog());
  st.seek(1);
  expect_sent(st, 19, 1, 3);
  Sent b = send(st, 19);  // staging 4..5, then on into the ring
  TEST_ASSERT_EQUAL_UINT32(4, b.first);
  TEST_ASSERT_EQUAL_UINT32(10, b.n);
  TEST_ASSERT_TRUE(b.at_end);  // cursor 14
  push_range(st, 14, 15);
  TEST_ASSERT_FALSE(st.flash_active());
  TEST_ASSERT_EQUAL_UINT32(7, st.oldest());
  TEST_ASSERT_EQUAL_UINT32(1, fake.writes);  // staging was never written
  TEST_ASSERT_EQUAL_UINT32(0, st.take_lost());
}

void test_store_flash_log_forgotten_when_caught_up() {
  FakeFlash<4, 4> fake;
  Store st(&fake, kHistory);
  push_range(st, 0, 12);
  expect_sent(st, 19, 0, 4);
  expect_sent(st, 19, 4, 8);  // cursor 12
  push_range(st, 12, 13);
  TEST_ASSERT_FALSE(st.flash_active());
  TEST_ASSERT_EQUAL_UINT32(5, st.oldest());
  TEST_ASSERT_EQUAL_UINT32(1, fake.writes);
}

void test_store_rewind_into_flash() {
  FakeFlash<4, 4> fake;
  Store st(&fake, kHistory);
  push_range(st, 0, 12);
  expect_sent(st, 19, 0, 4);
  expect_sent(st, 19, 4, 8);
  st.seek(2);
  TEST_ASSERT_EQUAL_UINT32(10, st.backlog());
  expect_sent(st, 19, 2, 2);
  expect_sent(st, 19, 4, 8);
}

void test_store_flash_ring_full_loses_oldest() {
  FakeFlash<4, 4> fake;
  Store st(&fake, kHistory);
  push_range(st, 0, 24);
  TEST_ASSERT_EQUAL_UINT32(4, st.take_lost());
  TEST_ASSERT_EQUAL_UINT32(4, st.oldest());
  TEST_ASSERT_EQUAL_UINT32(20, st.backlog());
  TEST_ASSERT_EQUAL_UINT32(4, fake.erases);
  TEST_ASSERT_EQUAL_UINT32(4, fake.writes);
  expect_sent(st, 19, 4, 4);  // cursor 8
  TEST_ASSERT_TRUE(st.service());
  TEST_ASSERT_EQUAL_UINT32(5, fake.erases);
  push_range(st, 24, 28);  // the sector forgotten now (4..7) was sent
  TEST_ASSERT_EQUAL_UINT32(0, st.take_lost());
  TEST_ASSERT_EQUAL_UINT32(8, st.oldest());
  push_range(st, 28, 32);
  TEST_ASSERT_EQUAL_UINT32(4, st.take_lost());
  TEST_ASSERT_EQUAL_UINT32(12, st.oldest());
  TEST_ASSERT_EQUAL_UINT32(20, st.backlog());
}

void test_store_sent_samples_in_lost_sector_not_counted() {
  FakeFlash<4, 4> fake;
  Store st(&fake, kHistory);
  push_range(st, 0, 12);
  expect_sent(st, 2, 0, 2);
  expect_sent(st, 2, 2, 2);  // cursor 4
  push_range(st, 12, 24);
  TEST_ASSERT_EQUAL_UINT32(0, st.take_lost());
  TEST_ASSERT_EQUAL_UINT32(4, st.oldest());
}

void test_store_runs_exhausted_spills_run_to_flash() {
  FakeFlash<4, 4> fake;
  Store st(&fake, kHistory);
  const uint32_t idx[] = {0, 1, 2, 3, 4, 10, 20, 30, 40};
  push_list(st, idx, 9);
  TEST_ASSERT_EQUAL_UINT32(0, st.take_lost());
  TEST_ASSERT_EQUAL_UINT32(0, st.oldest());
  TEST_ASSERT_EQUAL_UINT32(9, st.backlog());
  TEST_ASSERT_TRUE(st.flash_active());
  TEST_ASSERT_EQUAL_UINT32(1, fake.writes);
  expect_sent(st, 19, 0, 4);
  expect_sent(st, 19, 4, 1);
  expect_sent(st, 19, 10, 1);
  expect_sent(st, 19, 20, 1);
  expect_sent(st, 19, 30, 1);
  Sent last = send(st, 19);
  TEST_ASSERT_EQUAL_UINT32(40, last.first);
  TEST_ASSERT_EQUAL_UINT32(1, last.n);
  TEST_ASSERT_TRUE(last.at_end);
}

void test_store_gap_closes_sector_early() {
  FakeFlash<4, 4> fake;
  Store st(&fake, kHistory);
  const uint32_t idx[] = {0, 1, 2, 10, 11, 12, 13, 14, 15, 16, 17, 18};
  push_list(st, idx, 12);
  TEST_ASSERT_EQUAL_UINT32(1, fake.writes);
  Sent a = send(st, 19);
  TEST_ASSERT_EQUAL_UINT32(0, a.first);
  TEST_ASSERT_EQUAL_UINT32(3, a.n);
  TEST_ASSERT_FALSE(a.at_end);
  Sent b = send(st, 19);  // staging 10, then on into the ring
  TEST_ASSERT_EQUAL_UINT32(10, b.first);
  TEST_ASSERT_EQUAL_UINT32(9, b.n);
  TEST_ASSERT_TRUE(b.at_end);
}

// The ring is full of unsent samples and the reader is at staging: every push moves
// one sample into staging, but the read goes on into the ring, so the reader catches up.
void test_store_reader_at_staging_reaches_the_ring() {
  FakeFlash<8, 4> fake;
  SampleStore<8, 4, 8, 4> st(&fake, 4);
  for (uint32_t i = 0; i < 20; ++i) st.push(i, make_sample(i));
  uint32_t next = 20;
  size_t writes_after_10 = 0;
  for (int round = 1; round <= 30; ++round) {
    st.push(next, make_sample(next));
    st.push(next + 1, make_sample(next + 1));
    next += 2;
    Sent r = send(st, 4);
    if (round <= 10) {
      TEST_ASSERT_EQUAL_UINT32(4, r.n);
      TEST_ASSERT_EQUAL_UINT32(20 - 2 * round, st.backlog());
    } else {
      TEST_ASSERT_EQUAL_UINT32(2, r.n);
    }
    if (round == 10) writes_after_10 = fake.writes;
  }
  TEST_ASSERT_EQUAL_UINT32(0, st.backlog());
  TEST_ASSERT_EQUAL_UINT32(0, st.take_lost());
  TEST_ASSERT_FALSE(st.flash_active());
  TEST_ASSERT_EQUAL_UINT32(writes_after_10, fake.writes);
}

// The link can die before the box learns of it, so the newest "sent" samples may never
// have arrived. While the cursor stands still (a drop) they leave the ring: they must
// go to flash, not vanish, unless the ring still holds `history` sent samples.
void test_store_sent_history_goes_to_flash_during_a_drop() {
  FakeFlash<4, 4> fake;
  Store st(&fake, kHistory);
  push_range(st, 0, 8);
  expect_sent(st, 19, 0, 8);  // cursor 8
  push_range(st, 8, 13);      // 0..4 leave; the ring still holds 5, 6, 7 sent
  TEST_ASSERT_FALSE(st.flash_active());
  TEST_ASSERT_EQUAL_UINT32(5, st.oldest());
  push_range(st, 13, 14);     // 5 leaves: without it only 2 sent samples would be held
  TEST_ASSERT_TRUE(st.flash_active());
  TEST_ASSERT_EQUAL_UINT32(5, st.oldest());
  push_range(st, 14, 20);     // 6..11 leave; 5..8 fill a sector
  TEST_ASSERT_EQUAL_UINT32(1, fake.writes);
  TEST_ASSERT_EQUAL_UINT32(5, st.oldest());
  TEST_ASSERT_EQUAL_UINT32(12, st.backlog());
  st.seek(5);
  TEST_ASSERT_EQUAL_UINT32(15, st.backlog());
  expect_sent(st, 19, 5, 4);   // the sector
  expect_sent(st, 19, 9, 11);  // staging 9..11, then the ring 12..19
  TEST_ASSERT_EQUAL_UINT32(0, st.take_lost());
}

// With a backlog larger than ring - history the sent history no longer fits in RAM
// beside it: flash starts before the ring is full of unsent samples.
void test_store_flash_starts_when_history_no_longer_fits() {
  FakeFlash<4, 4> fake;
  Store st(&fake, kHistory);
  push_range(st, 0, 8);
  expect_sent(st, 19, 0, 8);  // cursor 8
  push_range(st, 8, 13);      // 5 unsent = ring - history: the history still fits
  TEST_ASSERT_FALSE(st.flash_active());
  expect_sent(st, 1, 8, 1);   // cursor 9; ring 5..12
  push_range(st, 13, 14);     // 5 leaves, 6, 7, 8 are the history
  TEST_ASSERT_FALSE(st.flash_active());
  TEST_ASSERT_EQUAL_UINT32(6, st.oldest());
  push_range(st, 14, 15);     // 6 leaves: 7, 8 would be all the history
  TEST_ASSERT_TRUE(st.flash_active());
  TEST_ASSERT_EQUAL_UINT32(6, st.oldest());
  TEST_ASSERT_EQUAL_UINT32(0, fake.writes);
}

// Sent samples that were given up were never counted lost. When the send position goes
// back to or below them they will never arrive: they are counted then, once.
void test_store_seek_below_what_is_held_counts_the_sent_samples_given_up() {
  Store st(nullptr, kHistory);
  push_range(st, 0, 8);
  expect_sent(st, 19, 0, 8);  // cursor 8
  push_range(st, 8, 16);      // 0..7 leave, sent
  TEST_ASSERT_EQUAL_UINT32(0, st.take_lost());
  st.seek(4);
  TEST_ASSERT_EQUAL_UINT32(4, st.take_lost());  // 4..7
  st.seek(4);
  TEST_ASSERT_EQUAL_UINT32(0, st.take_lost());  // asking twice adds nothing
  expect_sent(st, 19, 8, 8);
  st.seek(0);
  TEST_ASSERT_EQUAL_UINT32(4, st.take_lost());  // 0..3 were not counted before
  st.seek(0);
  TEST_ASSERT_EQUAL_UINT32(0, st.take_lost());
}

void test_store_seek_does_not_count_a_sample_twice() {
  Store st(nullptr, kHistory);
  // 4 and 5 were lost in the sensor: the caller has counted them.
  const uint32_t idx[] = {0, 1, 2, 3, 6, 7};
  push_list(st, idx, 6);
  expect_sent(st, 19, 0, 4);
  expect_sent(st, 19, 6, 2);  // cursor 8
  push_range(st, 8, 12);
  st.seek(10);                // 10 and 11 are unsent again
  push_range(st, 12, 20);     // 0..3, 6..9 leave sent; 10 and 11 leave unsent
  TEST_ASSERT_EQUAL_UINT32(2, st.take_lost());
  TEST_ASSERT_EQUAL_UINT32(12, st.oldest());
  st.seek(2);
  TEST_ASSERT_EQUAL_UINT32(6, st.take_lost());  // 2, 3, 6, 7, 8, 9
  expect_sent(st, 19, 12, 8);
}

void test_store_seek_counts_sent_samples_lost_with_flash() {
  {
    // The full flash ring overwrites its oldest sector: its sent part was not counted.
    FakeFlash<4, 4> fake;
    Store st(&fake, kHistory);
    push_range(st, 0, 12);
    expect_sent(st, 2, 0, 2);  // cursor 2
    push_range(st, 12, 24);    // sector 0..3 goes: 2 and 3 are counted, 0 and 1 were sent
    TEST_ASSERT_EQUAL_UINT32(2, st.take_lost());
    TEST_ASSERT_EQUAL_UINT32(4, st.oldest());
    st.seek(1);
    TEST_ASSERT_EQUAL_UINT32(1, st.take_lost());  // sample 1
    expect_sent(st, 19, 4, 4);
  }
  {
    // A sector that could not be written leaves a hole above samples still held: the
    // sent samples in the hole are counted too.
    FakeFlash<4, 4> fake;
    SampleStore<8, 4, 4, 4> st(&fake, 7);  // history 7: here every sample that leaves is staged
    push_range(st, 0, 8);
    expect_sent(st, 7, 0, 7);  // cursor 7
    push_range(st, 8, 12);     // 0..3 written to flash
    TEST_ASSERT_EQUAL_UINT32(1, fake.writes);
    fake.fail_next = 2;        // the erase for 4..7 fails, and the one in the next sector
    push_range(st, 12, 16);
    TEST_ASSERT_EQUAL_UINT32(1, st.take_lost());  // 7 was unsent
    TEST_ASSERT_EQUAL_UINT32(0, st.oldest());
    st.seek(2);
    TEST_ASSERT_EQUAL_UINT32(3, st.take_lost());  // 4, 5, 6; 2 and 3 are still held
    expect_sent(st, 19, 2, 2);
    expect_sent(st, 19, 8, 8);
  }
}

// The store remembers K runs of sent samples it gave up; one more and the oldest run is
// taken as received.
void test_store_remembers_as_many_given_up_runs_as_index_runs() {
  SampleStore<2, 4, 4, 4> st(nullptr, 0);
  // five runs of two samples with a hole after each, all sent, then pushed out
  for (uint32_t r = 0; r < 5; ++r) {
    st.push(r * 4, make_sample(r * 4));
    st.push(r * 4 + 1, make_sample(r * 4 + 1));
    Sent a = send(st, 19);
    TEST_ASSERT_EQUAL_UINT32(2, a.n);
  }
  st.push(20, make_sample(20));
  st.push(21, make_sample(21));
  TEST_ASSERT_EQUAL_UINT32(0, st.take_lost());
  st.seek(0);
  TEST_ASSERT_EQUAL_UINT32(8, st.take_lost());  // runs 4.., 8.., 12.., 16..; 0 and 1 are forgotten
}

void test_store_flash_failures_are_counted() {
  {
    FakeFlash<4, 4> fake;
    Store st(&fake, kHistory);
    fake.fail_next = 2;  // the first erase fails, and the one in the next sector
    push_range(st, 0, 12);
    TEST_ASSERT_EQUAL_UINT32(4, st.take_lost());
    TEST_ASSERT_EQUAL_UINT32(4, st.oldest());
    TEST_ASSERT_FALSE(st.flash_active());
    push_range(st, 12, 16);
    TEST_ASSERT_EQUAL_UINT32(0, st.take_lost());
    TEST_ASSERT_EQUAL_UINT32(1, fake.writes);
    TEST_ASSERT_EQUAL_UINT32(4, st.oldest());
  }
  {
    FakeFlash<4, 4> fake;
    Store st(&fake, kHistory);
    push_range(st, 0, 12);
    fake.fail_next = 1;  // the read of sector 0..3 fails
    expect_sent(st, 19, 4, 8);
    TEST_ASSERT_EQUAL_UINT32(4, st.take_lost());
    TEST_ASSERT_EQUAL_UINT32(12, st.cursor());
  }
}

// One failed erase or write costs nothing: the samples go to the next sector.
void test_store_one_failure_loses_nothing() {
  FakeFlash<4, 4> fake;
  Store st(&fake, kHistory);
  fake.fail_next = 1;
  push_range(st, 0, 16);
  TEST_ASSERT_EQUAL_UINT32(0, st.take_lost());
  TEST_ASSERT_EQUAL_UINT32(2, fake.last_written);
  expect_sent(st, 19, 0, 4);
  expect_sent(st, 19, 4, 4);
  expect_sent(st, 19, 8, 8);
}

// A sector that never works costs its own room only, wherever it is in the ring and
// whether the erase or the write fails, with and without erasing ahead.
void test_store_bad_sector_costs_only_its_own_room() {
  for (int mode = 0; mode < 4; ++mode) {
    for (size_t bad = 0; bad < 8; ++bad) {
      FakeFlash<8, 4> fake;
      (mode & 1 ? fake.bad_erase : fake.bad_write)[bad] = true;
      SampleStore<8, 4, 8, 4> st(&fake, kHistory);
      uint32_t lost = 0;
      for (uint32_t i = 0; i < 200; ++i) {
        st.push(i, make_sample(i));
        if (mode & 2) st.service();
        lost += st.take_lost();
        // 8 in RAM and at least 6 of the 7 closed sectors; the write that fails after an
        // erase ahead, or the skip, may have freed one sector early
        if (i >= 60) TEST_ASSERT_GREATER_OR_EQUAL_UINT32(8 + 5 * 4, st.backlog());
        if (i < 28) TEST_ASSERT_EQUAL_UINT32(0, lost);
      }
      TEST_ASSERT_EQUAL_UINT32(200, lost + st.backlog());
      TEST_ASSERT_EQUAL_UINT32(lost, st.oldest());  // only the oldest went
      uint32_t next = lost;
      while (next < 200) {
        Sent r = send(st, 19);
        TEST_ASSERT_EQUAL_UINT32(next, r.first);
        TEST_ASSERT_GREATER_THAN_UINT32(0, r.n);
        next += r.n;
      }
      TEST_ASSERT_EQUAL_UINT32(0, st.backlog());
    }
  }
}

// Erasing ahead steps past a bad sector, but when nothing can be erased it gives up
// until the next write: what is held must not be given up for it.
void test_store_service_gives_up_when_no_sector_erases() {
  FakeFlash<8, 4> fake;
  SampleStore<8, 4, 8, 4> st(&fake, kHistory);
  push_range(st, 0, 24);  // four sectors written
  TEST_ASSERT_EQUAL_UINT32(4, fake.writes);
  for (bool& b : fake.bad_erase) b = true;
  for (int i = 0; i < 100; ++i) TEST_ASSERT_FALSE(st.service());
  TEST_ASSERT_EQUAL_UINT32(0, st.take_lost());
  TEST_ASSERT_EQUAL_UINT32(0, st.oldest());
  TEST_ASSERT_EQUAL_UINT32(24, st.backlog());
}

void test_store_clear_keeps_ring_position() {
  FakeFlash<4, 4> fake;
  Store st(&fake, kHistory);
  push_range(st, 0, 12);
  TEST_ASSERT_EQUAL_UINT32(0, fake.last_written);
  st.clear();
  push_range(st, 0, 12);
  TEST_ASSERT_EQUAL_UINT32(2, fake.writes);
  TEST_ASSERT_EQUAL_UINT32(1, fake.last_written);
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
  RUN_TEST(test_store_spills_to_flash);
  RUN_TEST(test_store_no_flash_when_keeping_up);
  RUN_TEST(test_store_flash_keeps_history_until_ram_has_it);
  RUN_TEST(test_store_flash_log_forgotten_when_caught_up);
  RUN_TEST(test_store_rewind_into_flash);
  RUN_TEST(test_store_flash_ring_full_loses_oldest);
  RUN_TEST(test_store_sent_samples_in_lost_sector_not_counted);
  RUN_TEST(test_store_runs_exhausted_spills_run_to_flash);
  RUN_TEST(test_store_gap_closes_sector_early);
  RUN_TEST(test_store_reader_at_staging_reaches_the_ring);
  RUN_TEST(test_store_sent_history_goes_to_flash_during_a_drop);
  RUN_TEST(test_store_flash_starts_when_history_no_longer_fits);
  RUN_TEST(test_store_seek_below_what_is_held_counts_the_sent_samples_given_up);
  RUN_TEST(test_store_seek_does_not_count_a_sample_twice);
  RUN_TEST(test_store_seek_counts_sent_samples_lost_with_flash);
  RUN_TEST(test_store_remembers_as_many_given_up_runs_as_index_runs);
  RUN_TEST(test_store_flash_failures_are_counted);
  RUN_TEST(test_store_one_failure_loses_nothing);
  RUN_TEST(test_store_bad_sector_costs_only_its_own_room);
  RUN_TEST(test_store_service_gives_up_when_no_sector_erases);
  RUN_TEST(test_store_clear_keeps_ring_position);
  return UNITY_END();
}
