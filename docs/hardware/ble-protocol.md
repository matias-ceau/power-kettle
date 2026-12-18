# Power Kettle: Bluetooth protocol

This page describes what the box says over Bluetooth Low Energy and what it
listens for. Everything is little-endian. The box advertises as
`PowerKettle`.

The code that defines these bytes is `firmware/lib/proto/proto.h` (box) and
`android/analysis/.../Protocol.kt` (Android). The golden bytes in their tests
are the same.

## Service and characteristics

One service, four characteristics. The UUIDs differ only in the fifth hex
digit.

| Name | UUID | Properties |
|---|---|---|
| Service | `f3a10001-6c1e-4b8e-9d2a-5e7c0b4a1d00` | |
| IMU stream | `f3a10002-6c1e-4b8e-9d2a-5e7c0b4a1d00` | notify |
| Control | `f3a10003-6c1e-4b8e-9d2a-5e7c0b4a1d00` | write, write without response |
| Status | `f3a10004-6c1e-4b8e-9d2a-5e7c0b4a1d00` | read, notify |
| Buffer | `f3a10005-6c1e-4b8e-9d2a-5e7c0b4a1d00` | read, notify |

## IMU packet (notified on the IMU stream)

| Offset | Type | Field |
|---|---|---|
| 0 | u16 | `seq`: packets sent in this run, wraps at 65536 |
| 2 | u32 | `first_index`: index of the first sample in the packet |
| 6 | u8 | `n`: number of samples, at most 19 |
| 7 | u8 | `flags`: bit0 means samples were lost just before this packet |
| 8 | n x 12 bytes | samples: `i16` ax, ay, az, gx, gy, gz (raw counts) |

A packet is 8 + 12 x n bytes. A jump in `first_index` (more than the previous
packet's `first_index + n`) means samples were lost.

## Status (28 bytes, version 1)

Read it, or get it by notification once a second and after every command.

| Offset | Type | Field |
|---|---|---|
| 0 | u8 | version = 1 |
| 1 | u8 | flags: bit0 streaming, bit1 low battery |
| 2 | u16 | battery, millivolts |
| 4 | u16 | sensor rate, Hz |
| 6 | u8 | accelerometer range, g |
| 7 | u8 | reserved, 0 |
| 8 | u16 | gyroscope range, degrees per second |
| 10 | i16 | raw sensor temperature (degrees C = 23 + raw / 512) |
| 12 | u32 | `dropped`: samples lost so far |
| 16 | u32 | `sample_index`: index the next sample will get |
| 20 | u64 | box time, microseconds |

## Buffer (16 bytes, version 1)

Read it, or get it by notification together with every status (once a second
and after every command).

| Offset | Type | Field |
|---|---|---|
| 0 | u8 | version = 1 |
| 1 | u8 | flags: bit0 `waiting`, bit1 `flash` |
| 2 | u16 | reserved, 0 |
| 4 | u32 | `run_id`: 0 when there has been no run since boot; otherwise a random non-zero number chosen at each `start` |
| 8 | u32 | `oldest_index`: index of the oldest sample the box still holds (the next sample index when it holds none) |
| 12 | u32 | `backlog`: samples held and not yet sent (0 when not streaming) |

`waiting` means a stream is running, the Bluetooth link was lost, and the box
sends nothing until it gets `resume` or `start`. It keeps sampling the whole
time, with the same indices as before. A stream that has waited 30 minutes
for `resume` or `start` is stopped by the box, whether or not a client is
connected (so a hung app that stays connected cannot keep the flash turning).
Every new link loss while waiting starts the 30 minutes again. `flash` means the box has had to move
samples out of RAM into its flash memory, which only happens when unsent
samples no longer fit in RAM.

`oldest_index` tells the client how far back it can ask. If the client asks
`resume` for something older, the box sends from `oldest_index`; the gap shows
up as a jump in `first_index`, and the lost samples are counted in `dropped`.
If the client asks for something the box has not produced yet, it waits for
that sample and sends nothing in the meantime.

`backlog` is how much the box still has to send. During catch-up after a
`resume` it falls as the box sends; when it is near zero the client has caught up.

## Commands (write to Control)

| Command | Bytes | Meaning |
|---|---|---|
| `start` | `01` | New run from index 0. Buffers are cleared. A new `run_id` is chosen. |
| `stop` | `02` | End the stream. Buffers are cleared. |
| `set_config` | `03` + u16 rate + u8 acc range + u16 gyro range (6 bytes) | Rate 100, 200, 400 or 800 Hz; accelerometer 2, 4, 8 or 16 g; gyroscope 125, 250, 500, 1000 or 2000 dps. Stops a running stream. |
| `ping` | `04` | Does nothing except trigger a status and buffer notification. |
| `resume` | `05` + u32 `next_index` (5 bytes) | Send again from sample `next_index`. Valid only as exactly 5 bytes; any other length is rejected. |

Any other length or value is rejected. A status and a buffer notification
follow every command.

`resume` only does something while a stream is running. The box sets its send
position to `next_index` (no further than the next sample it will produce) and
sends from the first sample it holds at or after that index. Sending
`resume` twice is harmless. While no stream is running it changes nothing; the
notifications that follow tell the client to send `start` instead.

## Reconnecting to a run that is still going

1. Connect and subscribe to the IMU stream, status and buffer.
2. Read the status and the buffer.
3. If the status says streaming and `run_id` is the one the client saved, send
   `resume` with the next index the client needs (one past the last sample it
   stored).
4. Otherwise (not streaming, a different `run_id`, or `run_id` 0) send
   `start`, and read the new `run_id` from the next buffer notification.
5. About a second after sending `resume`, check the next buffer notification.
   If it still says `waiting`, send `resume` again: a `resume` that arrives
   at the same moment as a link loss can be lost. Sending it twice is
   harmless.

## Speed

Right after connecting, the client should ask for an ATT MTU of 247 and a high
connection priority. The box fits up to 19 samples in a packet at that size;
with the default MTU of 23 a packet carries only one, which is far too slow
for 400 samples a second.

While connected, the client can also repair a jump in `first_index` by sending
`resume` with the index where the jump began. The box keeps at least the last
10 seconds of sent samples for this. It then sends again from there, and the
client discards the samples it already has.
