#pragma once
#include <esp_partition.h>

#include <cstddef>

#include "sample_store.h"

// The sample store's flash ring: sector `i` is the i-th 4096-byte sector of the
// `pkring` data partition (subtype 0x40). Samples are written from the start
// of a sector, 12 bytes each.
class PartitionFlash : public pk::FlashDev {
 public:
  // Finds the partition. False when it is missing (the box was flashed with an
  // older partition table) or smaller than kFlashSectors sectors.
  bool begin();

  bool erase(size_t sector) override;
  bool write(size_t sector, const pk::Sample* s, size_t count) override;
  bool read(size_t sector, size_t offset, pk::Sample* out, size_t count) override;

 private:
  const esp_partition_t* part_ = nullptr;
};
