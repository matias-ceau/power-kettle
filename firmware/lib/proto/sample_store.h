#pragma once
#include <cassert>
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
// Sent samples stay held as history. With a flash device a sent sample is given up
// only while the ring holds `history` newer sent ones (or when the flash ring is
// full or fails); with none, as soon as the room is needed for new samples.
//
// A sent sample that is given up is not counted lost: it normally arrived. The store
// remembers which indices went that way (up to K runs of consecutive indices), and
// counts them lost if the send position is later set back to or below them.
template <size_t N, size_t K, size_t S, size_t C>
class SampleStore {
  static_assert(C <= 0xFFFF, "a directory entry counts samples in 16 bits");
 public:
  // `history` must be smaller than the RAM ring: a ring that can never hold that many
  // sent samples would send every sample of a live stream to flash.
  SampleStore(FlashDev* flash, size_t history) : flash_(flash), history_(history) {
    assert(history < N);
  }

  // Forgets every sample; cursor = 0. The flash write position is kept.
  void clear() {
    ring_.clear();
    runs_.clear();
    forget_flash_log();
    gone_n_ = 0;
    cursor_ = 0;
    next_ = 0;
    lost_ = 0;
  }

  // `index` is greater than every index held. Makes room first (the oldest samples go
  // while all K index runs are in use and this one starts a new run, then while the
  // ring is full), then stores the sample: a pushed sample is always stored. A sample
  // that has to leave the ring goes to flash or is discarded (see evict_oldest).
  void push(uint32_t index, const Sample& s) {
    next_ = index + 1;
    while (!runs_.can_append(index)) evict_oldest();
    if (ring_.size() == N) evict_oldest();
    ring_.push(s);
    runs_.append(index);
  }

  // The next run of consecutive samples at or after the cursor, taken from one part of
  // the log only (one flash sector, the staging sector, or one index run of the ring),
  // except that a run continuing from staging into the ring's oldest run is read across
  // that boundary: copies up to `max`, sets *first to the first one's index and *at_end
  // to whether the samples returned include the newest one held. Returns the count, 0
  // when nothing is held at or after the cursor. A flash sector that cannot be read counts
  // its unsent samples lost and the cursor moves past it.
  size_t peek(Sample* out, size_t max, uint32_t* first, bool* at_end) {
    *first = cursor_;
    *at_end = true;
    for (size_t i = 0; i < closed_; ++i) {
      size_t sector = closed_sector(i);
      uint32_t f = dir_[sector].first;
      size_t c = dir_[sector].count;
      uint32_t end = f + static_cast<uint32_t>(c);
      if (end <= cursor_) continue;
      uint32_t start = cursor_ > f ? cursor_ : f;
      size_t avail = end - start;
      size_t n = avail < max ? avail : max;
      if (!flash_->read(sector, start - f, out, n)) {
        lost_ += unsent(f, c);
        cursor_ = end;
        continue;
      }
      *first = start;
      bool newer_held = i + 1 < closed_ || stage_count_ > 0 || !runs_.empty();
      *at_end = !newer_held && n == avail;
      return n;
    }
    if (stage_count_ > 0) {
      uint32_t end = stage_first_ + static_cast<uint32_t>(stage_count_);
      if (end > cursor_) {
        uint32_t start = cursor_ > stage_first_ ? cursor_ : stage_first_;
        size_t avail = end - start;
        size_t n = avail < max ? avail : max;
        for (size_t k = 0; k < n; ++k) out[k] = staging_[start - stage_first_ + k];
        *first = start;
        // A run that continues from staging into the ring is read on into the ring's
        // oldest run (never past it): while the ring is full of unsent samples every
        // push stages one more, and a reader stopping at staging's end would never
        // reach the ring.
        if (n == avail && n < max && !runs_.empty() && runs_.first(0) == end) {
          size_t ring_avail = runs_.count(0);
          size_t m = ring_avail < max - n ? ring_avail : max - n;
          m = ring_.peek_at(0, out + n, m);
          *at_end = runs_.size() == 1 && m == ring_avail;
          return n + m;
        }
        *at_end = runs_.empty() && n == avail;
        return n;
      }
    }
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
    *first = cursor_;  // the cursor may have moved past an unreadable sector
    return 0;
  }

  void advance(uint32_t first, size_t n) { cursor_ = first + static_cast<uint32_t>(n); }

  // The send position becomes `index`. Sent samples given up at or after it can no
  // longer arrive: they are counted lost now, and forgotten so that they count once.
  void seek(uint32_t index) {
    cursor_ = index;
    size_t kept = 0;
    for (size_t i = 0; i < gone_n_; ++i) {
      uint32_t first = gone_first_[i];
      uint32_t end = gone_end_[i];
      if (end > index) {
        lost_ += end - (first > index ? first : index);
        end = index;
      }
      if (end > first) {
        gone_first_[kept] = first;
        gone_end_[kept] = end;
        ++kept;
      }
    }
    gone_n_ = kept;
  }

  uint32_t cursor() const { return cursor_; }
  bool empty() const { return ring_.size() == 0; }

  // Index of the oldest sample held; the next sample index when nothing is held.
  uint32_t oldest() const {
    if (closed_ > 0) return dir_[closed_sector(0)].first;
    if (stage_count_ > 0) return stage_first_;
    return runs_.empty() ? next_ : runs_.first(0);
  }

  // Samples held with index >= cursor.
  uint32_t backlog() const {
    uint32_t total = 0;
    for (size_t i = 0; i < closed_; ++i) {
      const DirEntry& d = dir_[closed_sector(i)];
      total += unsent(d.first, d.count);
    }
    total += unsent(stage_first_, stage_count_);
    for (size_t i = 0; i < runs_.size(); ++i) total += unsent(runs_.first(i), runs_.count(i));
    return total;
  }

  // The flash log holds samples: a closed sector, or staged samples.
  bool flash_active() const { return closed_ > 0 || stage_count_ > 0; }

  // Erases the write sector ahead of the writer while the flash log is active; at most
  // one erase per call. True when it erased. A sector that cannot be erased is skipped;
  // after kMaxSkips of them it stops trying until the next write.
  bool service() {
    if (flash_ == nullptr || !flash_active() || write_erased_ || skips_ >= kMaxSkips) return false;
    write_erased_ = flash_->erase(write_sector_);
    if (!write_erased_) skip_sector();
    return write_erased_;
  }

  // Samples lost since the last call: unsent ones that had to go, and sent ones given
  // up that a later seek() asked for.
  uint32_t take_lost() {
    uint32_t n = lost_;
    lost_ = 0;
    return n;
  }

 private:
  // Sectors skipped between two writes. Bounded: an erase can take long, and each skip
  // costs the room of a sector, which must not go on when the whole flash fails.
  static constexpr size_t kMaxSkips = 2;

  // A closed sector; `count` 0: it was skipped because it could not be erased or written.
  struct DirEntry {
    uint32_t first;
    uint16_t count;
  };

  // Samples of the run [f, f + c) at or after the cursor.
  uint32_t unsent(uint32_t f, size_t c) const {
    size_t sent = 0;
    if (cursor_ > f) sent = cursor_ - f;
    if (sent > c) sent = c;
    return static_cast<uint32_t>(c - sent);
  }

  // Sector of closed sector `i`, 0 = oldest.
  size_t closed_sector(size_t i) const { return (write_sector_ + S - closed_ + i) % S; }

  // Samples in the ring with index below the cursor.
  size_t sent_in_ring() const {
    size_t total = 0;
    for (size_t i = 0; i < runs_.size(); ++i)
      total += runs_.count(i) - unsent(runs_.first(i), runs_.count(i));
    return total;
  }

  // Removes the ring's oldest sample `e` and decides where it goes:
  // - `e` is sent and the ring still holds `history` sent samples without it: `e` is
  //   discarded, and with it the whole flash log if it is active (it only holds
  //   older samples, all sent);
  // - otherwise `e` is staged for flash. That covers every unsent sample, and also a
  //   sent one the ring cannot spare: while the cursor stands still (a drop) the
  //   newest sent samples may never have arrived, so they are kept like unsent ones.
  // With no flash device `e` is simply dropped, and counted lost if unsent.
  void evict_oldest() {
    uint32_t e = runs_.front_first();
    Sample s;
    ring_.peek(&s, 1);
    ring_.drop(1);
    runs_.consume(1);
    bool sent = e < cursor_;
    if (flash_ == nullptr) {
      if (sent) {
        note_gone(e, 1);
      } else {
        ++lost_;
      }
      return;
    }
    if (sent && sent_in_ring() >= history_) {
      if (flash_active()) {
        for (size_t i = 0; i < closed_; ++i) {
          const DirEntry& d = dir_[closed_sector(i)];
          note_sent_gone(d.first, d.count);
        }
        note_sent_gone(stage_first_, stage_count_);
        forget_flash_log();
      }
      note_gone(e, 1);
      return;
    }
    stage(e, s);
  }

  // The samples [f, f + c) are given up: remembers the sent ones among them.
  void note_sent_gone(uint32_t f, size_t c) { note_gone(f, c - unsent(f, c)); }

  // Remembers that the sent samples [first, first + count) were given up. The runs are
  // kept joined: a run that touches another becomes part of it. When there are more
  // than K runs, the one with the lowest indices is dropped (those samples are then
  // taken as received).
  void note_gone(uint32_t first, size_t count) {
    if (count == 0) return;
    uint32_t end = first + static_cast<uint32_t>(count);
    size_t before = gone_n_;  // run that ends at `first`
    size_t after = gone_n_;   // run that starts at `end`
    for (size_t i = 0; i < gone_n_; ++i) {
      if (gone_end_[i] == first) before = i;
      if (gone_first_[i] == end) after = i;
    }
    if (before < gone_n_ && after < gone_n_) {
      gone_end_[before] = gone_end_[after];
      --gone_n_;
      gone_first_[after] = gone_first_[gone_n_];
      gone_end_[after] = gone_end_[gone_n_];
      return;
    }
    if (before < gone_n_) {
      gone_end_[before] = end;
      return;
    }
    if (after < gone_n_) {
      gone_first_[after] = first;
      return;
    }
    size_t slot = gone_n_;
    if (gone_n_ == K) {
      slot = 0;
      for (size_t i = 1; i < K; ++i)
        if (gone_first_[i] < gone_first_[slot]) slot = i;
      if (first < gone_first_[slot]) return;  // the new run is the lowest itself
    } else {
      ++gone_n_;
    }
    gone_first_[slot] = first;
    gone_end_[slot] = end;
  }

  // Adds `e` to staging, flushing first if it does not continue the staged run, and
  // after if staging is then full.
  void stage(uint32_t e, const Sample& s) {
    bool continues = e == stage_first_ + static_cast<uint32_t>(stage_count_);
    if (stage_count_ > 0 && (!continues || stage_count_ == C)) flush();
    if (stage_count_ == 0) stage_first_ = e;
    staging_[stage_count_] = s;
    ++stage_count_;
    if (stage_count_ == C) flush();
  }

  // Writes the staged samples to the write sector (erasing it first unless erased
  // ahead) and closes it. A sector that cannot be erased or written is skipped and the
  // next one is tried, until kMaxSkips were skipped since the last flush (one is always
  // tried); then the staged unsent samples are counted lost. Sent samples that go are
  // remembered as given up. Staging is empty afterwards.
  void flush() {
    bool ok = false;
    do {
      ok = write_erased_ || flash_->erase(write_sector_);
      if (ok) ok = flash_->write(write_sector_, staging_, stage_count_);
      write_erased_ = false;
      if (ok) {
        close_sector(DirEntry{stage_first_, static_cast<uint16_t>(stage_count_)});
      } else {
        skip_sector();
      }
    } while (!ok && skips_ < kMaxSkips);
    if (!ok) {
      lost_ += unsent(stage_first_, stage_count_);
      note_sent_gone(stage_first_, stage_count_);
    }
    stage_count_ = 0;
    skips_ = 0;
  }

  // The write sector does not work now: the writer goes on to the next one. It is tried
  // again when the ring comes round.
  void skip_sector() {
    ++skips_;
    close_sector(DirEntry{0, 0});
  }

  // Closes the write sector with `d`. When all S sectors are then closed, the oldest is
  // forgotten and its unsent samples counted lost, its sent ones remembered as given up.
  // Skipped sectors are not kept as the oldest: closed sector 0 always holds samples.
  void close_sector(const DirEntry& d) {
    dir_[write_sector_] = d;
    write_sector_ = (write_sector_ + 1) % S;
    ++closed_;
    if (closed_ == S) {
      const DirEntry& oldest = dir_[closed_sector(0)];
      lost_ += unsent(oldest.first, oldest.count);
      note_sent_gone(oldest.first, oldest.count);
      --closed_;
    }
    while (closed_ > 0 && dir_[closed_sector(0)].count == 0) --closed_;
  }

  // Drops every closed sector and the staged samples; the write position and whether
  // that sector is erased are kept, so wear goes round the ring.
  void forget_flash_log() {
    closed_ = 0;
    stage_count_ = 0;
  }

  FlashDev* flash_;
  size_t history_;  // sent samples to keep before the flash log may be forgotten
  RingBuffer<N> ring_;
  Segments<K> runs_;  // index runs of the ring's contents
  uint32_t cursor_ = 0;
  uint32_t next_ = 0;  // one past the highest index pushed
  uint32_t lost_ = 0;

  // Runs [first, end) of sent samples given up and never counted lost, in no order.
  uint32_t gone_first_[K] = {};
  uint32_t gone_end_[K] = {};
  size_t gone_n_ = 0;

  // Flash log: closed sectors end just before write_sector_, oldest first.
  DirEntry dir_[S] = {};
  size_t write_sector_ = 0;  // next sector to write
  size_t closed_ = 0;        // closed sectors held
  bool write_erased_ = false;  // write_sector_ erased since its last write
  size_t skips_ = 0;           // sectors skipped since the last flush
  Sample staging_[C];
  uint32_t stage_first_ = 0;
  size_t stage_count_ = 0;
};

}  // namespace pk
