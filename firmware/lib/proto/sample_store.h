#pragma once
#include <cstddef>
#include <cstdint>

#include "proto.h"
#include "ring_buffer.h"
#include "segments.h"

namespace pk {

// Sector-addressed sample storage. Capacity per sector is the store's C.
struct FlashDev {
  virtual ~FlashDev() = default;
  virtual bool erase(size_t sector) = 0;
  virtual bool write(size_t sector, const Sample* s, size_t count) = 0;  // sector erased before
  virtual bool read(size_t sector, size_t offset, Sample* out, size_t count) = 0;
};

// Holds the samples of one stream in index order and remembers how far they were
// sent. N RAM samples, K index runs in RAM, S flash sectors, C samples per sector.
//
// The cursor is a sample index: a sample is "sent" when its index is below it.
// Sent samples stay held (as history) until the room is needed for new ones.
template <size_t N, size_t K, size_t S, size_t C>
class SampleStore {
 public:
  SampleStore(FlashDev* flash, size_t history) : flash_(flash), history_(history) {}

  // Forgets every sample; cursor = 0.
  void clear() {
    ring_.clear();
    runs_.clear();
    cursor_ = 0;
    next_ = 0;
    lost_ = 0;
  }

  // `index` is greater than every index held. Makes room first (the oldest samples go
  // while all K index runs are in use and this one starts a new run, then while the
  // ring is full), then stores the sample: a pushed sample is always stored. An unsent
  // sample that has to go is counted lost.
  void push(uint32_t index, const Sample& s) {
    next_ = index + 1;
    while (!runs_.can_append(index)) evict_oldest();
    if (ring_.size() == N) evict_oldest();
    ring_.push(s);
    runs_.append(index);
  }

  // The next run of consecutive samples at or after the cursor: copies up to `max`,
  // sets *first to the first one's index and *at_end to whether the run reaches the
  // newest sample held. Returns the count, 0 when nothing is held at or after the cursor.
  size_t peek(Sample* out, size_t max, uint32_t* first, bool* at_end) {
    *first = cursor_;
    *at_end = true;
    size_t before = 0;  // ring samples in earlier runs
    for (size_t i = 0; i < runs_.size(); ++i) {
      uint32_t run_first = runs_.first(i);
      size_t run_count = runs_.count(i);
      uint32_t run_end = run_first + static_cast<uint32_t>(run_count);
      if (run_end > cursor_) {
        uint32_t start = cursor_ > run_first ? cursor_ : run_first;
        size_t avail = run_end - start;
        size_t n = avail < max ? avail : max;
        n = ring_.peek_at(before + (start - run_first), out, n);
        *first = start;
        *at_end = (i + 1 == runs_.size()) && n == avail;
        return n;
      }
      before += run_count;
    }
    return 0;
  }

  void advance(uint32_t first, size_t n) { cursor_ = first + static_cast<uint32_t>(n); }
  void seek(uint32_t index) { cursor_ = index; }
  uint32_t cursor() const { return cursor_; }
  bool empty() const { return ring_.size() == 0; }

  // Index of the oldest sample held; the next sample index when nothing is held.
  uint32_t oldest() const { return runs_.empty() ? next_ : runs_.first(0); }

  // Samples held with index >= cursor.
  uint32_t backlog() const {
    uint32_t total = 0;
    for (size_t i = 0; i < runs_.size(); ++i) {
      uint32_t run_first = runs_.first(i);
      uint32_t run_count = static_cast<uint32_t>(runs_.count(i));
      uint32_t run_end = run_first + run_count;
      if (run_end <= cursor_) continue;
      total += cursor_ > run_first ? run_end - cursor_ : run_count;
    }
    return total;
  }

  bool flash_active() const { return false; }

  // Erases ahead of the writer; true when it erased. Nothing to do in RAM only.
  bool service() { return false; }

  // Unsent samples lost since the last call.
  uint32_t take_lost() {
    uint32_t n = lost_;
    lost_ = 0;
    return n;
  }

 private:
  // Makes room in the full ring by removing its oldest sample.
  void evict_oldest() {
    uint32_t e = runs_.front_first();
    if (e >= cursor_) ++lost_;  // no flash tier yet: an unsent sample cannot be kept
    ring_.drop(1);
    runs_.consume(1);
  }

  FlashDev* flash_;
  size_t history_;  // sent samples to keep (used by the flash tier)
  RingBuffer<N> ring_;
  Segments<K> runs_;  // index runs of the ring's contents
  uint32_t cursor_ = 0;
  uint32_t next_ = 0;  // one past the highest index pushed
  uint32_t lost_ = 0;
};

}  // namespace pk
