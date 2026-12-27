#include "flash_ring.h"

#include <esp_timer.h>

#include "config.h"

static_assert(sizeof(pk::Sample) == 12, "flash holds samples as 12 raw bytes");

namespace {
constexpr size_t kSectorBytes = 4096;
static_assert(kSectorSamples * sizeof(pk::Sample) <= kSectorBytes, "a sector's samples fit in it");
}  // namespace

bool PartitionFlash::begin() {
  part_ = esp_partition_find_first(ESP_PARTITION_TYPE_DATA,
                                   static_cast<esp_partition_subtype_t>(0x40), "pkring");
  if (part_ != nullptr && part_->size < kFlashSectors * kSectorBytes) part_ = nullptr;
  return part_ != nullptr;
}

bool PartitionFlash::erase(size_t sector) {
  if (part_ == nullptr) return false;
  int64_t t0 = esp_timer_get_time();
  esp_err_t err = esp_partition_erase_range(part_, sector * kSectorBytes, kSectorBytes);
  uint32_t took_us = static_cast<uint32_t>(esp_timer_get_time() - t0);
  if (took_us > longest_erase_us_) longest_erase_us_ = took_us;
  return err == ESP_OK;
}

bool PartitionFlash::write(size_t sector, const pk::Sample* s, size_t count) {
  if (part_ == nullptr) return false;
  esp_err_t err = esp_partition_write(part_, sector * kSectorBytes, s, count * sizeof(pk::Sample));
  return err == ESP_OK;
}

bool PartitionFlash::read(size_t sector, size_t offset, pk::Sample* out, size_t count) {
  if (part_ == nullptr) return false;
  esp_err_t err = esp_partition_read(part_, sector * kSectorBytes + offset * sizeof(pk::Sample),
                                     out, count * sizeof(pk::Sample));
  return err == ESP_OK;
}
