#include "ble_link.h"

#include <Arduino.h>
#include <NimBLEDevice.h>

#include <atomic>

#include "config.h"

namespace {

NimBLECharacteristic* g_imu = nullptr;
NimBLECharacteristic* g_status = nullptr;
NimBLECharacteristic* g_buffer = nullptr;
CommandHandler g_on_command = nullptr;

// Written from the NimBLE host task, read from the loop task.
std::atomic<uint16_t> g_conn{BLE_HS_CONN_HANDLE_NONE};
std::atomic<uint16_t> g_mtu{0};
// Number of the live connection, 0 when there is none.
std::atomic<uint32_t> g_live{0};
// Connections so far. Only the NimBLE host task touches it.
uint32_t g_connections = 0;

// Log only: the connection interval decides how many packets per second the
// phone can take (the stream needs about 21), so it belongs in the serial log.
void print_conn_params(const char* what, const NimBLEConnInfo& info) {
  unsigned itvl_us = info.getConnInterval() * 1250u;  // unit is 1.25 ms
  Serial.printf("[ble] %s: interval %u.%02u ms, latency %u, timeout %u ms\n", what,
                itvl_us / 1000, (itvl_us % 1000) / 10, info.getConnLatency(),
                info.getConnTimeout() * 10u);
}

class ServerCallbacks : public NimBLEServerCallbacks {
  void onConnect(NimBLEServer*, NimBLEConnInfo& info) override {
    g_mtu = info.getMTU();  // 23 until an MTU exchange completes
    g_conn = info.getConnHandle();
    if (++g_connections == 0) g_connections = 1;  // 0 means "nobody"
    g_live = g_connections;  // last: whoever sees the number finds the handle set
    Serial.printf("[ble] connected %s, mtu %u\n", info.getAddress().toString().c_str(),
                  info.getMTU());
    print_conn_params("connection", info);
    // setMTU() only sets the value offered in an exchange; not every central
    // starts one, so the peripheral does. The result arrives in onMTUChange.
    int rc = ble_gattc_exchange_mtu(info.getConnHandle(), nullptr, nullptr);
    if (rc != 0) Serial.printf("[ble] mtu exchange not started, rc %d\n", rc);
  }

  void onDisconnect(NimBLEServer*, NimBLEConnInfo&, int reason) override {
    g_live = 0;
    g_conn = BLE_HS_CONN_HANDLE_NONE;
    g_mtu = 0;
    Serial.printf("[ble] disconnected, reason 0x%X; advertising\n", reason);
    NimBLEDevice::startAdvertising();
  }

  void onMTUChange(uint16_t mtu, NimBLEConnInfo& info) override {
    if (info.getConnHandle() == g_conn) g_mtu = mtu;
    Serial.printf("[ble] mtu %u -> %u samples/packet\n", mtu,
                  static_cast<unsigned>(pk::max_samples_for_mtu(mtu)));
  }

  void onConnParamsUpdate(NimBLEConnInfo& info) override {
    print_conn_params("connection updated", info);
  }

  void onPhyUpdate(NimBLEConnInfo&, uint8_t tx_phy, uint8_t rx_phy) override {
    Serial.printf("[ble] phy tx %u, rx %u (1 = 1M, 2 = 2M, 3 = coded)\n", tx_phy, rx_phy);
  }
};

class ControlCallbacks : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* chr, NimBLEConnInfo&) override {
    NimBLEAttValue v = chr->getValue();
    pk::Command c = pk::parse_command(v.data(), v.length());
    // One central at a time: the write comes from the latest connection.
    if (g_on_command) g_on_command(c, g_connections);
  }
};

ServerCallbacks g_server_cb;
ControlCallbacks g_control_cb;

}  // namespace

void BleLink::begin(CommandHandler on_command) {
  g_on_command = on_command;

  NimBLEDevice::init(kDeviceName);
  NimBLEDevice::setMTU(kPreferredMtu);  // preferred ATT MTU offered in the exchange

  NimBLEServer* server = NimBLEDevice::createServer();
  server->setCallbacks(&g_server_cb);

  NimBLEService* svc = server->createService(kUuidService);
  g_imu = svc->createCharacteristic(kUuidImuStream, NIMBLE_PROPERTY::NOTIFY);
  NimBLECharacteristic* control =
      svc->createCharacteristic(kUuidControl, NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_NR);
  control->setCallbacks(&g_control_cb);
  g_status = svc->createCharacteristic(kUuidStatus, NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY);
  uint8_t zero[pk::kStatusLen] = {};
  g_status->setValue(zero, sizeof(zero));
  g_buffer = svc->createCharacteristic(kUuidBuffer, NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY);
  uint8_t zero_buffer[pk::kBufferLen] = {};
  g_buffer->setValue(zero_buffer, sizeof(zero_buffer));

  // Flags + 128-bit service UUID fill most of the 31-byte advertising
  // payload, so the name goes into the scan response.
  NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
  adv->enableScanResponse(true);
  adv->addServiceUUID(kUuidService);
  adv->setName(kDeviceName);
  NimBLEDevice::startAdvertising();
  Serial.println("[ble] advertising as " + String(kDeviceName));
}

bool BleLink::connected() const { return g_conn != BLE_HS_CONN_HANDLE_NONE; }

size_t BleLink::max_samples() const {
  if (!connected()) return 0;
  return pk::max_samples_for_mtu(g_mtu);
}

uint32_t BleLink::connection() const { return g_live; }

bool BleLink::send_imu(const uint8_t* data, size_t len, uint32_t connection) {
  if (connection == 0 || g_live != connection) return false;
  uint16_t conn = g_conn;
  if (conn == BLE_HS_CONN_HANDLE_NONE) return false;
  // notify() returns false when NimBLE could not allocate/queue the packet
  // (mbuf pool exhausted while the link is congested).
  return g_imu->notify(data, len, conn);
}

void BleLink::keep_advertising() {
  static bool idle_last_call = false;
  bool idle = !connected() && !NimBLEDevice::getAdvertising()->isAdvertising();
  // Two calls in a row: the instant between the controller accepting a
  // connection and the connect callback must not look like a dead radio.
  if (idle && idle_last_call) {
    bool ok = NimBLEDevice::startAdvertising();
    Serial.printf("[ble] not connected and not advertising: restart %s\n", ok ? "ok" : "failed");
  }
  idle_last_call = idle;
}

bool BleLink::send_status(const uint8_t* data, size_t len) {
  g_status->setValue(data, len);  // what a GATT read returns
  uint16_t conn = g_conn;
  if (conn == BLE_HS_CONN_HANDLE_NONE) return true;  // nobody to notify
  return g_status->notify(data, len, conn);
}

bool BleLink::send_buffer(const uint8_t* data, size_t len) {
  g_buffer->setValue(data, len);  // what a GATT read returns
  uint16_t conn = g_conn;
  if (conn == BLE_HS_CONN_HANDLE_NONE) return true;  // nobody to notify
  return g_buffer->notify(data, len, conn);
}
