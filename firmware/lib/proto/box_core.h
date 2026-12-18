#pragma once
#include <cstddef>
#include <cstdint>

#include "proto.h"

namespace pk {

// Run state of the sensor box over a sample store: starting, stopping, link loss,
// `resume`, counting lost samples and building IMU packets. `Store` is a SampleStore.
template <class Store>
class BoxCore {
 public:
  explicit BoxCore(Store& store) : store_(store) {}

  // New run: store cleared, sample index 0, seq 0, nothing dropped.
  void start(uint32_t run_id) {
    store_.clear();
    run_id_ = run_id;
    streaming_ = true;
    waiting_ = false;
    sample_index_ = 0;
    seq_ = 0;
    dropped_ = 0;
    loss_ = false;
    have_packet_ = false;
  }

  // Stream off, store cleared. run_id, sample index and dropped keep their values.
  void stop() {
    streaming_ = false;
    waiting_ = false;
    store_.clear();
    have_packet_ = false;
  }

  // Sending restarts at sample index `next_index` (at most the next sample index).
  // Samples at or after it that were sent and are no longer held are counted in
  // `dropped` and flagged on the next packet. False and no change when not streaming.
  bool resume(uint32_t next_index) {
    if (!streaming_) return false;
    store_.seek(next_index < sample_index_ ? next_index : sample_index_);
    collect_lost();
    waiting_ = false;
    have_packet_ = false;
    return true;
  }

  // The link dropped: keep sampling, send nothing until resume or start.
  void link_lost() {
    if (streaming_) waiting_ = true;
  }

  // `n` frames were lost in the sensor before the next sample.
  void skip(uint32_t n) {
    if (!streaming_) return;
    sample_index_ += n;
    dropped_ += n;
    loss_ = true;
  }

  // `n` new samples, one index each. Ignored when not streaming.
  void add(const Sample* s, size_t n) {
    if (!streaming_) return;
    for (size_t i = 0; i < n; ++i) {
      store_.push(sample_index_, s[i]);
      ++sample_index_;
      collect_lost();
    }
  }

  // Encodes the next IMU packet into `out` (kImuHeader + max_samples * kSampleBytes
  // bytes). Returns its length, or 0: not streaming, waiting, nothing to send, or the
  // samples that came back are fewer than max_samples, reach the newest one held and
  // allow_partial is false. Does not move the cursor.
  size_t next_packet(uint8_t* out, size_t max_samples, bool allow_partial) {
    have_packet_ = false;
    if (!streaming_ || waiting_ || max_samples == 0 || max_samples > kMaxSamples) return 0;
    Sample buf[kMaxSamples];
    uint32_t first = 0;
    bool at_end = false;
    size_t n = store_.peek(buf, max_samples, &first, &at_end);
    collect_lost();
    if (n == 0) return 0;
    if (n < max_samples && at_end && !allow_partial) return 0;
    have_packet_ = true;
    packet_first_ = first;
    packet_n_ = n;
    return encode_imu(out, seq_, first, loss_ ? 1 : 0, buf, n);
  }

  // The packet of the last next_packet() went out: move past it.
  void packet_sent() {
    if (!have_packet_) return;
    store_.advance(packet_first_, packet_n_);
    ++seq_;
    loss_ = false;
    have_packet_ = false;
  }

  bool service() { return streaming_ ? store_.service() : false; }

  bool streaming() const { return streaming_; }
  bool waiting() const { return waiting_; }
  uint32_t run_id() const { return run_id_; }
  uint32_t sample_index() const { return sample_index_; }
  uint32_t dropped() const { return dropped_; }

  BufferFields buffer_fields() const {
    BufferFields f;
    f.flags = static_cast<uint8_t>((waiting_ ? 1 : 0) | (store_.flash_active() ? 2 : 0));
    f.run_id = run_id_;
    f.oldest_index = store_.empty() ? sample_index_ : store_.oldest();
    f.backlog = streaming_ ? store_.backlog() : 0;
    return f;
  }

 private:
  // Samples the store lost are counted and flagged on the next packet.
  void collect_lost() {
    uint32_t lost = store_.take_lost();
    if (lost > 0) {
      dropped_ += lost;
      loss_ = true;
    }
  }

  Store& store_;
  bool streaming_ = false;
  bool waiting_ = false;
  uint32_t run_id_ = 0;
  uint32_t sample_index_ = 0;
  uint16_t seq_ = 0;
  uint32_t dropped_ = 0;
  bool loss_ = false;
  bool have_packet_ = false;
  uint32_t packet_first_ = 0;
  size_t packet_n_ = 0;
};

}  // namespace pk
