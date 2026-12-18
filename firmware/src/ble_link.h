#pragma once
#include <cstddef>
#include <cstdint>

#include "proto.h"

// `connection` is the number of the connection the command was written on
// (see BleLink::connection()).
using CommandHandler = void (*)(const pk::Command&, uint32_t connection);

// GATT peripheral "PowerKettle": imu_stream (notify), control (write),
// status (read + notify), buffer (read + notify). One central at a time.
//
// NimBLE callbacks run on the NimBLE host task, not the Arduino loop task:
// the CommandHandler is called from there, so it must only hand the command
// over (e.g. through a FreeRTOS queue). The other functions are safe to call
// from the loop.
class BleLink {
 public:
  void begin(CommandHandler on_command);
  bool connected() const;

  // Number of the live connection, 0 when nobody is connected. Connections are
  // counted from 1 and a number is never used again, so the loop can tell a
  // new connection from the one it knew even if it never saw the gap between
  // them.
  uint32_t connection() const;

  // Samples per IMU packet for the current connection's ATT MTU (0 if none).
  size_t max_samples() const;

  // Notifies an IMU packet to connection number `connection`. Returns false
  // if that is not the live connection, or if the packet could not be queued
  // (e.g. no free mbufs); the caller keeps the data and retries later.
  bool send_imu(const uint8_t* data, size_t len, uint32_t connection);

  // Updates the readable status value and notifies it. Returns false if
  // somebody is connected and the notification could not be queued: the
  // caller sends it again later.
  bool send_status(const uint8_t* data, size_t len);

  // The same for the buffer value.
  bool send_buffer(const uint8_t* data, size_t len);

  // Safety net for "the box must always be discoverable": call about once a
  // second from the loop. Advertising is restarted in the disconnect callback;
  // if that restart failed, nothing else would try again. This restarts it
  // when there is no connection and the radio is not advertising on two calls
  // in a row. Does nothing in normal operation.
  void keep_advertising();
};
