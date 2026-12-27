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
The 30 minutes run from the link loss that made the stream wait; a later
connection that comes and goes without `resume` or `start` does not start
them again.

A stream is sent only to the connection whose `start` or `resume` the box
applied. When that connection ends the stream waits, and a client that
connects next gets no IMU packets until it writes `resume` or `start`.

`flash` means the box has moved samples out of RAM into its flash memory.
RAM holds 20 seconds of samples (8000). The box writes flash when the unsent
samples and the last 10 seconds of sent ones no longer fit there together,
that is when more than 10 seconds of samples are unsent: about 10 seconds
into a link loss.

`oldest_index` tells the client how far back it can ask. If the client asks
`resume` for something older, the box sends from the oldest sample it holds;
the gap shows up as a jump in `first_index`. If the client asks for
something the box has not produced yet, the box carries on with the next
sample it produces.

How much the box holds:

- Samples it has not sent: 20 seconds in RAM and about 9.5 minutes more in
  flash. Older ones are lost and counted in `dropped` at once.
- Samples it has sent: at least the last 10 seconds (4000 samples), also
  during a link loss and during the catch-up after it, because sent samples
  that no longer fit in RAM go to flash with the unsent ones. This is what
  lets a client ask again for packets that were on their way when the link
  broke. The box holds less than that only after a link loss of more than
  about 9 minutes (the flash is full and its oldest part is overwritten),
  when flash sectors fail (one bad sector costs only its own room, under a
  second of samples), or when the box has no flash partition (then
  sent samples are held only as long as they stay in RAM).
- Sent samples the box has given up are not counted when they go: the client
  probably has them. They are counted in `dropped`, and flagged in the next
  packet, when a `resume` asks for an index at or below them. The box
  remembers 16 separate stretches of such samples; with more, the oldest
  stretch is taken as received.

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
follow every command, and they are sent before any IMU packet the box sends
after the command.

The box applies a command a moment after the write, not inside it. A command
written on a connection that has ended by then is dropped, so a write can be
lost even though the phone reported it as done.

`resume` only does something while a stream is running. The box sets its send
position to `next_index` (no further than the next sample it will produce) and
sends from the first sample it holds at or after that index. Sent samples at
or after `next_index` that it no longer holds are counted in `dropped`.
Writing `resume` twice loses nothing: the box may send the same samples
twice, and nothing is counted twice. While no stream is running `resume`
changes nothing; the notifications that follow tell the client to send
`start` instead.

## What a client does

These rules are implemented once, in `android/box/.../BoxClient.kt`; the
Android app uses it, and the tests run it against the simulated box.

The client remembers two things about the run it records: its `run_id`, and
the next index it needs (one past the last sample it stored).

### Starting a run

1. Read the buffer value and note its `run_id`.
2. Write `start`, with response.
3. The new run is the first buffer value, notified or read, whose `run_id`
   differs from the one noted in step 1. Save that `run_id`; the next index
   needed is 0. IMU packets that arrive before it belong to the old run and
   are not stored. (A notification made just before the box applied `start`
   can arrive after the write, so "the next notification" is not enough.)
4. If a buffer notification still carries the old `run_id` five seconds after
   the write, the write was lost: write `start` again.
5. If a later notification says not streaming although the client did not ask
   for it, the box ended the stream: start a run again.

### Reconnecting to a run that is still going

1. Connect and subscribe to the IMU stream, status and buffer.
2. Read the status and the buffer.
3. If the status says streaming and `run_id` is the one the client saved,
   write `resume`, with response, with the next index it needs. Otherwise
   (not streaming, a different `run_id`, or `run_id` 0) start a run as above.
4. The first IMU packet that arrives is the answer to the `resume`: the box
   sends none while it waits. If it starts above the index asked for, see
   "When the answer starts later than asked".
5. If a buffer notification still says `waiting` one second after the
   `resume` was written, write it again: the write was lost.
6. If the notifications that follow the `resume` say not streaming, or carry
   another `run_id`, the run ended in the meantime: start a run.

### When the answer starts later than asked

If the answer to `resume(i)` starts with a `first_index` above `i`, the box
may still hold the samples between: the first packet of its answer may have
been lost on the way. So the client asks once more before it accepts a gap:

1. It stores nothing from this answer and writes the same `resume(i)` again,
   with response.
2. The box is sending now, so the second answer is found as in "Repairing a
   gap while connected", steps 2 to 4: it is the first packet that goes
   back. The packets until then are set aside, the one that started too late
   first.
3. If the second answer starts at `i`, nothing is missing. If it also starts
   above `i`, the samples from `i` up to its `first_index` are gone for
   good: the client records the gap, carries on from that `first_index`, and
   never asks for them again.

This holds after a reconnect and on a live connection alike. Nothing is
stored between the two answers, so the file stays in index order.

What `dropped` says about a gap the client accepts: samples the box no
longer held, and samples lost in the sensor, are counted in `dropped`. The
box cannot count what it sent and still holds. So a gap is not in `dropped`
when the first packet of both answers was lost on the way, or when the
client gave up because neither `resume` arrived (step 4 below).

### Repairing a gap while connected

A jump in `first_index` on a live connection means packets were lost on the
way, or samples were lost in the sensor. The client can ask for them again:

1. Do not store the packet that revealed the jump: set it aside. Write
   `resume`, with response, with the next index the client needs.
2. Packets that were already on their way arrive next. They carry on where
   the packet before them ended, or later. Set them aside too.
3. The answer is the first packet whose `first_index` is below the end
   (`first_index + n`) of the packet before it: the stream went back. Drop
   what was set aside (the box sends it again). If the answer starts at the
   index asked for, store it and carry on; if it starts above, see "When the
   answer starts later than asked".
4. If the stream has not gone back two seconds after the `resume`, write it
   once more. If it still has not gone back two seconds later, either the
   box has nothing to send again or neither `resume` arrived: keep what was
   set aside, record the gap before it and carry on.

### What goes into the file

- A packet that starts below the next index the client needs holds samples
  it already has (the box sends samples twice when `resume` was written
  twice). It is never written to a `.pkraw` file: programs that read the
  file begin a new run wherever `first_index` goes back. If such a packet
  also carries newer samples, those are not stored either; the jump that
  follows is repaired like any other.
- A packet sent during a catch-up arrives long after its samples were
  taken. The time of a sample comes from its index and the box time in the
  status, never from when its packet arrived.

## Speed

Right after connecting, the client should ask for an ATT MTU of 247 and a high
connection priority. The box fits up to 19 samples in a packet at that size;
with the default MTU of 23 a packet carries only one, which is far too slow
for 400 samples a second.
