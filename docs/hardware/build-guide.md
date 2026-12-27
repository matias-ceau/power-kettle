# Power Kettle: hardware build guide

This guide takes you from a bag of parts to a working sensor stuck on the
kettlebell and streaming data to your phone. You do not need to know embedded
programming. If you can solder a few wires onto small modules and use a
multimeter, you can do all of it.

Plan about one evening for the soldering and one more day for the epoxy to
cure.

Source of truth for pins and parts: spec
[section 3](../superpowers/specs/2026-10-14-power-kettle-design.md). If this
guide and the spec ever disagree, tell me; the spec wins for pins.

Contents

1. [What you are building](#1-what-you-are-building)
2. [Parts and tools](#2-parts-and-tools)
3. [Wiring](#3-wiring)
4. [Before you solder: check the BMI160 pin labels](#4-before-you-solder-check-the-bmi160-pin-labels)
5. [Build order](#5-build-order)
6. [Flash the firmware](#6-flash-the-firmware)
7. [First power-up checks](#7-first-power-up-checks)
8. [Soak test (30 minutes)](#8-soak-test-30-minutes)
   - [8a. Buffer checks (needs the Android app)](#8a-buffer-checks-needs-the-android-app)
9. [Mounting on the bell](#9-mounting-on-the-bell)
10. [Enabling GitHub Pages (one-time)](#10-enabling-github-pages-one-time)
11. [Troubleshooting](#11-troubleshooting)

---

## 1. What you are building

A flat box that sticks to the flat front face of the bell with magnets.
Inside:

- a **BMI160** motion sensor (accelerometer plus gyroscope) that measures how
  the bell moves 400 times per second;
- an **ESP32-C3 SuperMini**, a thumb-sized computer with Bluetooth that reads
  the sensor and sends the numbers to your phone;
- a **LiPo battery** with a **TP4056** charger board and a **slide switch**.

The box does no analysis. It just sends raw numbers; the phone saves them and
a Python program analyses them later.

How it behaves:

| Switch | What happens |
|---|---|
| **ON** | The device runs from the battery. If a USB cable is plugged in, the C3 runs from the cable and the battery charges too, though possibly not quite to full. |
| **OFF** | The device is off. Plug a USB cable into the C3 and the battery charges fully; the C3 runs from the cable, so you can flash it at the same time. |

One USB port does everything: the socket on the C3 itself. If that socket is
hard to reach in your box, a USB-C breakout on the side can be added as a
second, power-only charge port.

Power path when running: LiPo, TP4056 (it also cuts the battery off if it gets
too empty), slide switch, a diode, the C3's **5V** pin. There is no boost
converter: the C3's own regulator turns the battery's 3.5 to 4.2 V into
3.3 V, which also powers the sensor.

## 2. Parts and tools

Everything in this list is in the `hardware` inventory except the box, the
magnets, the steel plate and the epoxy.

| Part | Notes |
|---|---|
| ESP32-C3 SuperMini | Bluetooth 5, USB-C (charging, flashing and serial log). Has an onboard 3.3 V regulator fed from its 5V pin. |
| BMI160 breakout (purple GY-BMI160) | The motion sensor. |
| LiPo cell, **Liter 602535** (3.7 V, 2.22 Wh, which is 600 mAh) | Roughly 6 h of streaming (an estimate; the soak test measures yours). |
| TP4056 charger module, 4.2 V 1 A, **with protection** | The protected version has **two extra small chips next to the TP4056 chip, marked DW01A and 8205A**, and 6 solder pads: **IN+**, IN− (not used), **B+, B−** (battery), **OUT+, OUT−** (load). The plain 4-pad one has no over-discharge protection; do not use it. Its own USB-C socket is **not used**. |
| **3 × 22 Ω** resistors, quarter-watt | Wired side by side (in parallel) in the wire that feeds the charger. They are a bottleneck: see "Charge current" in section 3. |
| Slide switch, 3 pins | Battery on/off. Only the middle pin and one outer pin are used. |
| **S8550** transistor (PNP, TO-92) | Lets USB power reach the charger, and stops the battery from feeding the charger when there is no cable. A BC327 also works, but its legs are in the opposite order. |
| **2 × 1N5819** diodes (1N5817 also works) | D1 between the switch and the C3; D2 for the transistor. |
| 4-LED battery gauge (optional) | Shows the charge level while the switch is ON. |
| 220 Ω and 2.2 kΩ resistors | For the transistor. |
| 2 × 100 kΩ resistors | Battery voltage divider. |
| USB-C female breakout, 4 pads (optional) | A second charge port on the side of the box. Power only: V and G are used, D+ and D− stay empty. |
| Flat box with a clear lid, a thin steel plate for its floor, several magnets | See section 9. |
| Two-part epoxy (5 to 30 min type) | For the plate, the magnets and the sensor board. |

Also: thin hookup wire (silicone, 26 to 30 AWG, red, black and a few other
colours), heat-shrink tubing or Kapton tape, and a thin rubber pad (see
section 9).

Tools: soldering iron with a fine tip, solder, flux, solder wick, wire cutters
and strippers, **multimeter** (resistance, continuity beep, DC voltage),
tweezers, a USB **data** cable (not a charge-only cable) for flashing, and a
desktop or laptop with Chrome.

Safety with the LiPo: never short the two wires together, never puncture or
bend the cell, never solder on it while it is connected to anything powered,
and keep the protected TP4056 in the circuit. If it ever gets hot, swells or
smells, disconnect it and stop using it.

## 3. Wiring

> **To charge fully: switch OFF, then plug the cable into the C3.**
> With the switch ON it also charges, but may stop a little short of full.
>
> **Never plug a charger into the TP4056's own USB-C socket.** It would bypass
> the three 22 Ω resistors and charge the cell at 1 A, well over what it
> tolerates. Fill that socket with hot glue or tape it over.

![Wiring diagram](wiring.svg)

A printable step-by-step version of this guide, two sides of A4 with a
picture for each step: [build-sheet.pdf](build-sheet.pdf). It is the same
circuit, built the perfboard way: the small parts go on the power board of
section 9 first, then the modules are wired to it one at a time.

Plain-text version of the same wiring (if the picture does not display, open
[wiring.svg](wiring.svg) directly):

| From | To | Why |
|---|---|---|
| LiPo | TP4056 **B+** / **B−** | Battery connects to the charger board's battery pads. **B− is NOT ground.** Only the battery's negative wire goes to B−; the ground of the circuit is **OUT−**. B− is the unprotected battery side: anything else connected to it bypasses the protection chip. |
| TP4056 **OUT+** | slide switch | The switch cuts power to everything after it. |
| switch output | diode **D1** → C3 **5V** (stripe at the C3 end) | The C3's own regulator makes 3.3 V from the battery voltage. The diode stops USB power from flowing straight into the battery. |
| 4-LED battery gauge **+** / **−** (optional) | switch output / GND | Wired after the switch so it is lit only when ON and drains nothing when OFF. Not straight on the battery: an always-lit gauge would empty the cell in days. Mount it under the clear lid next to the TP4056, away from the C3's antenna end. |
| TP4056 **OUT−** | C3 **GND** | Ground. |
| C3 **5V** | S8550 **emitter** | The 5V pin is also where the power from a USB cable in the C3 arrives. |
| S8550 **collector** | three 22 Ω in parallel → TP4056 **IN+** | The charger's supply, current-limited by the resistors. |
| switch output | diode **D2** → "sense point" (stripe at the sense-point end) | The sense point is just the place where D2, the 220 Ω and the 2.2 kΩ meet. D2 stops the gauge from glowing while you charge with the switch OFF. |
| sense point | 220 Ω → S8550 **base** | On battery alone, the base sits at the same voltage as the emitter, which keeps the transistor off. |
| sense point | 2.2 kΩ → GND | With a USB cable in, the emitter is higher than the base and the transistor conducts. |
| C3 **3V3** | BMI160 **3V3** | Powers the sensor from the C3's regulator. Use the board's **3V3** pin, not its VIN pin (VIN goes through the breakout's own regulator, which we skip). |
| C3 **GND** | BMI160 **GND** | Common ground. |
| C3 **GPIO6** | BMI160 **SDA** | I²C data line (the two-wire bus the sensor talks over). |
| C3 **GPIO7** | BMI160 **SCL** | I²C clock line. Runs at 400 kHz. |
| C3 **GPIO3** | BMI160 **INT1** | Sensor taps this pin when 20 new samples are ready. |
| TP4056 **OUT+** (before the switch) → 100 kΩ → C3 **GPIO4** → 100 kΩ → GND | divider, see diagram | Battery voltage sensing. The C3's ADC (analogue-to-digital converter, the part that measures voltage) can only measure about 0 to 2.5 V in the mode the firmware uses, so two equal resistors halve the battery's 3.0 to 4.2 V. The firmware doubles the reading. |
| BMI160 **CS** | 3V3 (high) | Tells the sensor to use I²C rather than SPI. |
| BMI160 **SAO** (sometimes labelled SDO) | GND (low) | Selects I²C address 0x68. The firmware also finds the chip at 0x69 (SAO high), but the pin must not be left open. |
| Optional breakout **V** / **G** | C3 **5V** / **GND** | A second charge port. D+ and D− stay empty. |

The TP4056's **IN−** pad stays empty. It is the same point as B−; the charge
current finds its way back through OUT− and the protection chip.

**S8550 legs.** Hold it with the flat side facing you and the legs pointing
down. Left to right: **emitter, base, collector**.

Pins to leave alone: **GPIO2, GPIO8, GPIO9**. These are "strapping" pins that
the C3 reads at power-up to decide how to boot, so loads on them can stop it
starting. GPIO8 is the onboard LED, which the firmware uses for status.
GPIO9 is the BOOT button.

Notes:

- **Charge current.** The TP4056 tries to push 1 A into the battery, and a
  600 mAh cell should get about half that or less. The three 22 Ω resistors
  are a bottleneck in the charger's supply wire: all the charge current has
  to pass through them, and a resistor only lets through as much current as
  the voltage across it allows. Side by side they make 7.3 Ω, so the current
  cannot exceed (5 V − battery voltage) ÷ 7.3 Ω: about 270 mA with an empty
  cell and about 150 mA for most of the charge. Three are used, rather than
  one, because together they turn up to half a watt into heat and each is
  only rated for a quarter. A full charge takes roughly 4 to 5 h and may stop
  a little short of 100 %, which is harmless. The TP4056's LED may flicker
  while the cell is low (below about 3.6 V): that is the chip running into
  the limit.
- **Charging never happens under load.** Whenever a cable is in, the C3's 5V
  pin is higher than the battery, so D1 blocks and the C3 runs from the
  cable, not from the battery. Without a cable, the transistor keeps the
  charger disconnected.
- **The optional breakout** has no CC resistors, so a charger with a USB-C
  socket will not power it: use a **USB-A to USB-C** cable there. The C3's
  own socket works with any cable. Never have cables in both at once.
- The divider taps **OUT+ before the switch**. On a protected TP4056, OUT+ is
  electrically the same wire as B+ (the battery positive), so the reading is
  the true battery voltage. It draws about 20 µA all the time, even with the
  switch off, which is why you should not leave the battery for months
  without charging.
- **Low battery.** Without a boost, the C3's regulator needs the battery to
  be at about 3.5 V or more. Below that the C3 starts to reset, which shows
  as the LED restarting and the connection dropping. That is roughly where
  the firmware's "Low battery" warning (3.5 V, fast blink) sits, and a LiPo
  should be recharged around there anyway. The exact point depends on the
  regulator on your C3 board; the soak test shows yours. Do not leave the
  device switched on overnight.
- **BOOT button.** It does nothing while the box is running: the slide
  switch is the only power control, and the firmware never sleeps or turns
  anything off by itself. BOOT is only used in section 6, held while the
  cable goes in, if the C3 does not show up for flashing.

## 4. Before you solder: check the BMI160 pin labels

BMI160 breakout boards from different sellers label pins slightly differently,
and some already have CS or SAO tied to something on the board, either by a
tiny resistor or by a hard connection. Check yours first. Two small settings
matter:

- **CS** (chip select). The BMI160 decides at power-up whether to talk I²C or
  SPI based on CS. For I²C, **CS must be high** (3.3 V).
- **SAO / SDO**. This sets the I²C address: **low = 0x68**, high = 0x69. The
  firmware tries both, so either is fine, but the pin must be tied one way or
  the other: left open, the address is undefined.

Steps (board unpowered, nothing connected to it):

1. Look at the board silkscreen (the printed text). Write down the order of
   the pins. Typical labels: VIN (or VCC), 3V3, GND, SCL, SDA, CS, SAO (some
   boards print SDO instead of SAO), **INT1**, **INT2**. We use INT1 only;
   leave INT2 unconnected.
2. Set the multimeter to **resistance (Ω)**, not the continuity beep. A beep
   only tells you the resistance is below a few tens of ohms; it cannot tell
   a hard connection from a small resistor, and that difference matters here.
   First measure **3V3 to GND**: it should read high (kΩ or more, possibly
   climbing slowly). If it reads near 0 Ω, the board is faulty; stop.
3. Measure these four pairs and write the four numbers down:
   **CS to 3V3**, **CS to GND**, **SAO to 3V3**, **SAO to GND**.
   Read each as: near 0 Ω (under about 10 Ω) = hard connection; a few kΩ to a
   few hundred kΩ = a resistor to that rail; "OL" or very high = no
   connection.
4. Decide, checking **both** rails each time:
   - **CS**: if it is hard-connected to **GND** (near 0 Ω to GND), **stop**: a
     jumper from CS to 3V3 would short 3V3 to GND through it. Cut the board's
     tie, or use a different board. If CS already reads a resistor or hard
     connection to 3V3, nothing to do. If it reads a resistor to GND (a pull-
     down), the jumper to 3V3 still works but wastes a little current. If it
     reads open to both, add a short jumper from CS to 3V3 in the build.
   - **SAO**: if it is already tied (hard or by a resistor) to GND or to 3V3,
     nothing to do: the firmware finds the chip at either address (0x68 or
     0x69). If it is open to both, add a jumper from SAO to GND. Never add a
     jumper to a rail the pin is hard-tied to the other rail of.
5. Check the labels against the wiring table in section 3. The diagram uses
   the names SDA, SCL, INT1, CS, SAO. If your board prints something different
   for any of them, trust the silkscreen and look the board up.

## 5. Build order

Three principles:

- **Solder the wires onto the TP4056 before the battery goes on.** Once the
  battery is attached, OUT+ and B+ are always live.
- **Switch OFF and no USB cable while soldering**, every time.
- Test each stage before the next one hides it.

### Step 1: check the TP4056 board (no battery)

*No battery: nothing is connected to this board yet.*

1. Confirm the board is the **protected** kind: two extra small chips near
   the TP4056 marked **DW01A** and **8205A**, and six pads. If you cannot find
   them, do not use the board.
2. Two continuity checks (multimeter on the beep setting):
   - **B+ to OUT+: beeps.** Same wire.
   - **B− to OUT−: no beep.** The protection chip sits between them; they must
     never be joined.
3. **Block the board's own USB-C socket** with hot glue or tape. Nothing ever
   plugs in there.

### Step 2: pre-wire the TP4056 pads (still no battery)

*No battery.* Soldering is easier while the board is dead. Use wires long
enough to reach where each part will sit in the box.

1. Twist the legs of the **three 22 Ω** resistors together at each end, so
   they sit side by side, and solder each end. Measure across the bundle:
   about **7 Ω**. Solder one end to **IN+**; leave the other end free and
   cover the bundle with heat-shrink.
2. **OUT+**: a red wire (to the switch), plus one leg of the first
   **100 kΩ** divider resistor. Cover it, leaving the other end free.
3. **OUT−**: a black wire (to a C3 GND pad).

### Step 3: attach the battery

1. Find the battery's red (+) and black (−) wires. With a multimeter on DC
   volts, red probe on the red wire: you should read about 3.3 to 4.2 V with
   a **positive** sign. A negative sign means the wire colours are swapped
   (go by the meter, not the colour).
2. Strip and tin the wire ends cleanly: no stray strands. Cover the bare end
   of the **black** wire with Kapton tape, then solder the **red** wire to
   **B+**. Only then uncover the black wire and solder it to **B−**. Keep the
   iron tip away from the neighbouring pad: B+ and B− are close together, and
   a short across the cell is dangerous. From now on the red OUT+ wire and
   the divider resistor are live: keep their free ends taped until you solder
   them.
3. Measure between **OUT+** and **OUT−**: the battery voltage (3.3 to
   4.2 V). 0 V here is normal on some protected boards until a charger has
   been connected once; the charge test in section 7 will wake it.

### Step 4: switch and gauge

*No USB cable.*

1. Solder the slide switch into the red OUT+ wire (the middle pin and one
   outer pin). Cover the joints with heat-shrink.
2. Optional gauge: its **+** to the switch-output side of the red wire, its
   **−** to the black OUT− wire.
3. **Measure.** Switch **ON**: the switch output to OUT− reads the battery
   voltage, and the gauge lights. Switch **OFF**: 0 V, gauge dark.
4. Leave the switch **OFF**.

### Step 5: the C3, the diodes and the transistor

*Switch OFF, no USB cable.*

1. Switch output → **D1** → C3 **5V** pad, with the diode's **stripe at the
   C3 end**. Black OUT− wire → a C3 **GND** pad.
2. Switch output → **D2**, stripe pointing **away** from the switch. The
   striped end of D2 is the **sense point**. Solder two resistors to it:
   **2.2 kΩ** to ground (a C3 GND pad), and **220 Ω** to the S8550's **base**
   (middle leg).
3. S8550 **emitter** (left leg, flat side facing you) → C3 **5V** pad.
   S8550 **collector** (right leg) → the free end of the 22 Ω bundle.
4. The divider: solder the free end of the first 100 kΩ (the one on OUT+) to
   one end of the second 100 kΩ. Solder the other end of the second resistor
   to a C3 **GND** pad. Solder a short wire from the **junction between the
   two resistors** to **GPIO4**.
5. Optional breakout: **V** → C3 **5V** pad, **G** → C3 **GND** pad.
6. Cover every bare joint and the transistor's legs so nothing shorts.
   **Do not** connect anything to GPIO2, GPIO8 or GPIO9.

### Step 6: the sensor

*Switch OFF, no USB cable.*

1. Decide on the CS / SAO wires from your section 4 notes.
2. Solder C3 **3V3** to BMI160 **3V3**, GND to GND, **GPIO6 to SDA**,
   **GPIO7 to SCL**, **GPIO3 to INT1**.
3. Add the CS-to-3V3 and SAO-to-GND jumpers only if your section 4 notes say
   so.
4. Check the I²C wires have not swapped: SDA is GPIO6, SCL is GPIO7.

### Step 7: checks before the first power-up

*Switch OFF, no USB cable.*

1. Multimeter in continuity mode: no solder bridges between neighbouring pads
   (SDA to SCL should not beep). C3 **5V** to **GND** and C3 **3V3** to
   **GND** should not beep (the meter may chirp for an instant as capacitors
   charge; a steady beep is a short).
2. Visual check: the switch output goes through D1 to the C3's **5V** pad,
   not 3V3, and both diode stripes point away from the switch.

Then flash the firmware (section 6) and do the power-up checks (section 7)
with everything still loose on the desk. It is far easier to fix a wire now
than inside the box.

## 6. Flash the firmware

"Flashing" means copying the program onto the C3. You only do it once, or
again when the firmware is updated.

Flash with the switch **OFF**: the C3 runs from the cable and the battery
charges meanwhile. (With the switch ON it also works.)

1. Use **desktop Chrome or Edge** (Safari, Firefox and Android Chrome do not
   work for this). The page needs the firmware to be published first; see
   [section 10](#10-enabling-github-pages-one-time).
2. Plug the **C3's own USB-C socket** into the computer with a USB **data**
   cable. The optional breakout carries no data and cannot be used for this.
3. Open <https://matias-ceau.github.io/power-kettle/flash.html>.
4. Click **Install**, pick the C3 in the list that pops up (it often appears
   as "USB JTAG/serial debug unit" or "ESP32-C3"), and confirm. It takes about
   30 s. Wait for "Installation complete".
5. If the C3 does not show up in the list: unplug it, **hold the BOOT button**
   (tiny button on the board), plug it back in while holding it, release, then
   try again.

**Boxes flashed before the buffer firmware need one more flash.** This
firmware version changes how the chip's storage is laid out: it sets aside a
part of the flash memory to hold sensor samples while the phone is away. The
web flasher always writes the whole image, so one run of the steps above is
enough. A box that was flashed with an older version must be flashed once
more this way; flashing only the program, without the layout, leaves the box
without that storage (it still works, but keeps only the last 20 seconds).
After flashing, open the serial monitor (see the end of section 7) and reset
the box: the log shows

```
[flash] pkring: 672 sectors
```

If it shows `[flash] no pkring partition: RAM buffer only (reflash the full
image)` instead, flash again with the web flasher.

For developers (needs PlatformIO and the repo checked out):

```bash
cd firmware && pio run -e c3 -t upload
```

## 7. First power-up checks

The C3's onboard LED has three modes: slow blink 1 Hz = advertising (waiting
for a phone), solid on = connected, fast blink 5 Hz = **low battery (below
3500 mV)**. Low battery **overrides** the other two: once the battery has
read below 3500 mV, the LED fast-blinks even while connected, and it goes
back to normal only when the reading is above 3600 mV again (on the charger).

**Part A: charging (switch OFF, cable in the C3).** Right after flashing,
cable still in.

1. One LED on the **TP4056** shows charging (usually red), changing to
   another colour (usually green or blue) when full.
2. **Measure the charge current:** multimeter on DC volts across the 22 Ω
   bundle. The reading divided by 7.3 is the current in amps: expect **0.5 to
   2 V**, which is about 70 to 270 mA. **Above 2.2 V, unplug and tell me.**
3. After a few minutes the cell must not be warm at all. The resistor bundle,
   the transistor and the TP4056 chip may be warm.
4. The gauge stays **dark** while charging with the switch OFF. If it glows,
   D2 is the wrong way round.

**Part B: C3 on USB.** Cable still in, switch either way.

5. **Record page connects.** On an Android phone with Bluetooth and location
   switched on, open Chrome and go to
   <https://matias-ceau.github.io/power-kettle/record.html>. Tap **Connect**,
   pick **PowerKettle**. The panel at the top of the page changes from "Not
   connected" to **Ready** and shows the battery reading. This first visit
   needs internet. The phone then keeps a copy of the page, and from the next
   time on the page also opens without internet.
6. **Battery mV is plausible**: within about 50 to 100 mV of your multimeter
   reading at OUT+ to OUT−. While charging it reads higher than the resting
   battery; that is normal.
7. **Start recording**. The panel says **Recording**, the clock runs and
   **Link** says OK. Scroll down to the **Details** card and watch it for 10
   to 20 seconds with the sensor lying still:
   - **Samples** keeps climbing.
   - **Rate (Hz)** settles at about **400** (anything within about 396 to 404
     is fine; the chip clock is up to about 1 % off by design and the analysis
     corrects for it).
   - **Gaps** stays at 0, **Runs** stays at 1, and **Dropped** stays at 0.
     (A Runs count above 1 means the Bluetooth link dropped and the page
     reconnected; data around each drop is lost.)
   - No "Bluetooth MTU too small" or "No data from the box" banner.
8. **Bluetooth packet size (serial log).** Open the serial monitor (see the
   end of this section) and connect the record page again. The log must show
   `[ble] mtu 247 -> 19 samples/packet` shortly after `[ble] connected`. (The
   line `[ble] connection: interval ... ms` next to it is the pace the phone
   chose; note it if a recording ever shows gaps.) A
   smaller MTU (for example `mtu 23 -> 1 samples/packet`) means the phone did
   not accept a larger packet size: the recording still works but sends far
   more, smaller packets; try another phone or update Chrome.

**Part C: on battery (USB unplugged).**

9. Unplug the cable, then **switch ON**: within a couple of seconds the LED
   blinks slowly (or fast, if the battery is below 3500 mV: charge it).
10. Measure C3 **5V** to **GND**: the battery voltage minus about 0.3 V (so
    3.4 to 3.9 V); C3 **3V3** to **GND**: about **3.3 V**. Measure TP4056
    **IN+** to **OUT−**: **under 1 V**, and the TP4056's LEDs are dark (the
    transistor is keeping the charger off).
11. Connect with the record page: LED solid, battery reading close to the
    multimeter at OUT+. Do one short recording (Start, wait 20 s, Stop &
    save), then check the file with `python -m powerkettle info FILE.pkraw`
    (see [recording-protocol.md](recording-protocol.md) for how to get it
    onto a computer). You want 1 run, about 400 Hz, 0 gaps.
12. Switch OFF: the LED goes out.

If the sensor is not found, the serial log shows the problem. Open the serial
monitor (`pio device monitor -b 115200` or any serial terminal at **115200
baud** on the C3's USB port). If the BMI160 is not detected it prints the chip
ID failure (once for each of the two addresses) and retries every second. See
troubleshooting.

## 8. Soak test (30 minutes)

A soak test checks that nothing falls over during a long recording. It
catches loose wires, a bad Bluetooth setup, a flaky battery, or a noisy power
supply.

1. Fully charge the LiPo (**switch OFF**, cable in the C3, until the TP4056's
   LED shows "full"). Unplug. Put the sensor on the desk, **not moving**.
2. Switch ON. Put the phone next to it (within 1 m) with the screen on and
   Chrome in the foreground. Turn off battery saver. The record page keeps the
   screen awake by itself.
3. On the record page, note the **Battery** reading (mV). Tap **Start
   recording**.
4. Leave for **30 minutes** without touching the sensor, the desk or the
   phone.
5. Note the **Battery** reading again, then tap **Stop & save**.
6. Get the file onto a computer (see
   [recording-protocol.md](recording-protocol.md), "Getting files to your
   computer") and run:

   ```bash
   pip install git+https://github.com/matias-ceau/power-kettle
   python -m powerkettle info pk-YYYYMMDD-HHMMSS.pkraw
   ```

**Pass criteria**

| Line in the output | Expected |
|---|---|
| `runs:` | **1** |
| `rate` on the run line | **400 ± 4 Hz** (396 to 404), and the line must **not** say `nominal` (that means the rate was not measured from the sensor's status data) |
| `gaps:` | **0** (and 0 samples dropped) |
| `duration:` | about 1800 s (30 min) |
| `samples:` | about 720,000 |
| `quietest 1 s:` `acc noise` | about **2 to 4 mg**; above about **8 mg** means extra noise |
| `quietest 1 s:` `gyro noise` | about **0.1 °/s**; above about **0.3 °/s** means extra noise |
| `quietest 1 s:` `\|acc\|` | **0.95 to 1.05 g** (gravity; the sensor's own offset accounts for the spread) |

The noise figures are my estimates from the BMI160 datasheet, so your first
numbers become the baseline. If the noise is clearly above them, check for a
loose ground wire, or solder a 10 µF capacitor between the BMI160's 3V3 and
GND pins, and repeat.

Also write down the **battery drop** (mV at start minus mV at end). A healthy
cell should lose only a small amount in 30 minutes (my expectation is a few
tens of mV, but this is a first measurement, so your number becomes the
baseline). A drop of 200 mV or more suggests an old cell or extra current
draw. Keep the numbers; they tell you the real runtime.

If it does not pass: more than 1 run means the phone and sensor disconnected;
gaps mean data was lost (phone too far away, Chrome in the background, battery
saver). Try again closer; if it keeps happening, tell me and bring the file.

## 8a. Buffer checks (needs the Android app)

The firmware keeps sampling when the phone's Bluetooth link drops. It holds
the samples (20 seconds fit in its memory; from about 10 seconds into a drop
it also writes them to its flash storage, which holds about 9.5 minutes) and
sends them when the phone asks again. These checks prove that on the real
box. Nothing here has run on hardware yet, so your
numbers are the first.

Checks 1 and 2 need only the box and the record page. **Checks 3 to 7 need
the Android app** (README, "The Android app"), because only the app asks the
box to send again after a drop. The app itself has only been tried with a
simulated box: these checks are its first real ones too. The record page does not: after a drop it starts a new
run, as before.

What you need: the box with the new firmware (section 6), a computer with the
serial monitor open (`pio device monitor -b 115200`, or any serial terminal at
115200 baud) and the USB cable in the C3, the phone, and a clock. With a
cable in, the C3 runs from the cable whatever the switch says (section 1), so
the switch cannot reset it. For checks 3 to 6 and 8 leave the cable in and the
box on the desk, within 1 m of the phone (except while you walk away in
check 4a). Check 7 is the exception: it runs on the battery, with the cable
out.

**How to read the serial log.** Lines you will see, and what they mean:

| Line | Meaning |
|---|---|
| `[ble] link lost: stream continues into the buffer` | The phone went away; the box keeps sampling. Good. |
| `[cmd] resume from N: sending` | The phone came back and asked for the samples from number N. Good. |
| `[cmd] resume from N: ignored, not streaming` | The box was not recording any more (for example it gave up after 30 minutes of waiting). The app should then send `start` and begin a new run. |
| `[cmd] dropped: its connection is gone` | A command from the phone arrived just as its connection ended, and the box ignored it. The app sends it again after it reconnects. Harmless. |
| `[flash] longest sector erase N ms` | After `resume` and `stop`: the longest time the flash storage has needed to clear one sector since the box was switched on. The box cannot read the sensor meanwhile. |
| `[imu] FIFO loss: ~N frames skipped` | The box was too late reading the sensor and lost samples. **This is the line to watch for.** |
| `[ble] no resume for 30 min: stream stopped` | The phone never came back and the box gave up (check 8). |

For every drop test below: start a recording in the app, wait about 20
seconds, then do the drop as written, wait until the app has caught up, tap
Stop and save, and read the summary the app shows (number of runs, number of
gaps).

In the app: tap Connect, then Start. The first line says the state of the link
("catching up: N samples still on the box" is the backlog). After Stop the
session's line in the list is the summary: "Complete, no gaps" means 1 run and
0 gaps, otherwise each loss has its own line. `dropped` is "lost by the box"
on the recording screen.

### The checks

1. **Boot log.** Plug the cable into the C3 and wait a few seconds until the
   computer has found the board. Open the serial monitor. Then press the
   **RST** button on the C3 once: the box starts again and prints its boot
   lines. (The order matters: the monitor has nothing to open before the
   board is plugged in, and by the time it has opened, the lines of the first
   start are gone.) Read the lines `[flash] pkring: ...` and
   `[boot] free heap ...`. (Free heap is the working memory the box has left.
   The Bluetooth part needs a good share of it, so too little would make
   connections fail.)
2. **Soak test as before.** Do the 30-minute soak test of section 8 again with
   the web record page, with no drop, and compare with its pass table.
   Nothing changed for the page. Then, as a separate short recording of about
   a minute, switch the phone's Bluetooth off for 10 seconds in the middle and
   on again: the page reconnects and starts a new run, so the record shows 2
   runs (as it did before).
3. **Short drop, 10 seconds.** Phone Bluetooth off for 10 seconds, then on.
4. **One-minute drop.** Phone Bluetooth off for 60 seconds, then on. During
   this the box writes to its flash storage (it starts about 10 seconds into
   a drop). Erasing flash takes time, and the sensor can hold only about 0.2
   seconds of samples, so this proves the box reads the sensor in time.

   **4a. The same, walking away.** Leave the phone's Bluetooth on. Walk away
   with the phone until the app shows the box as gone, stay away for 60
   seconds, then come back and let the app reconnect. Switching Bluetooth
   off is the cleanest drop there is; walking away is the usual one. The
   link fades, and the last packets the box sent before it noticed never
   reach the phone, so the phone has to ask for them again.
5. **Eight-minute drop.** Phone Bluetooth off for 8 minutes, then on. The box
   now holds nearly all of its capacity. Time how long the app takes to catch
   up. A simulated box catches up in under 2 minutes, but it does not model
   the time the real flash takes, so the real box may need somewhat longer.
   What matters is no gap and no `FIFO loss` line; send the time you measure
   to the developer. While the app catches up, watch its backlog number (how
   much the box still has to send): it should keep falling, with a new value
   about every second.

   **5a. Stop during a catch-up.** Phone Bluetooth off for 3 minutes, then
   on. When the app has been catching up for about 10 seconds, tap Stop
   and confirm with "Stop now".
6. **Twelve-minute drop.** Phone Bluetooth off for 12 minutes, then on. This
   is more than the box can hold, so it must lose the oldest part and say so.
7. **Box switched off and on in the middle of a session.** Charge the
   battery first (switch OFF, cable in, until the TP4056's LED shows "full",
   as in section 8): a low battery makes the box restart by itself and
   spoils the check. Unplug the cable (the box then runs on the battery; a
   cable would keep it powered). Switch ON, let the app connect and record
   for about 20 seconds. Switch the box OFF, wait 10 seconds, switch ON, let
   the app reconnect and record for another 20 seconds, then stop. There is
   no serial log in this check.
8. **Phone never comes back (optional, 35 minutes).** Record, switch the
   phone's Bluetooth off (or take the phone out of range) and leave it for 35
   minutes. Then switch Bluetooth on and start a new recording.

### Pass table

| # | What you see | Pass |
|---|---|---|
| 1 | `[flash] pkring: 672 sectors` | Present. |
| 1 | `[boot] free heap N` | N is **60,000 or more**. |
| 2 | Section 8 pass table | Same as before: 1 run, about 400 Hz, 0 gaps. |
| 2 | The 10 s drop on the record page | 2 runs, no error banner that stays. |
| 3 | App summary | **1 run, 0 gaps.** Serial log: `link lost`, then `resume from`. |
| 4 | App summary | **1 run, 0 gaps.** |
| 4 | Serial log | **No** `[imu] FIFO loss` line anywhere between `link lost` and `resume from`. |
| 4 | Serial log | `[flash] longest sector erase N ms`, printed after `resume from`: N is **below 100**. Write N down and send it to the developer either way: the sensor's memory holds about 200 ms at 400 Hz but only about 106 ms at 800 Hz. |
| 4a | App summary | **1 run, 0 gaps.** |
| 4a | Serial log | `link lost`, then `resume from`, and **no** `[imu] FIFO loss` line between them. |
| 5 | Serial log | N of the last `[flash] longest sector erase N ms` line, after Stop: note it as in check 4 (many more sectors have been cleared by now). |
| 5 | App summary | **1 run, 0 gaps.** |
| 5 | Catch-up | The app's catch-up display ends, with the link staying connected the whole time. About 2 minutes is expected; somewhat longer is not a fail by itself, but send the time to the developer. |
| 5 | Backlog number during catch-up | It keeps moving: a new, smaller value about every second until it is near zero. |
| 5 | Serial log | **No** `[imu] FIFO loss` line. |
| 5a | Stop during catch-up | The app stops within about 2 seconds of the tap, and the serial log shows `[cmd] stop`. |
| 6 | App summary | **1 run, with one gap of roughly 2 to 3 minutes** (it may show as two gaps next to each other). The app shows the gap. |
| 6 | Serial log | No `[imu] FIFO loss` line (the lost part is the oldest samples, dropped on purpose, not missed by the sensor). |
| 7 | App summary | **2 runs**: what is recorded after the restart is a second run, not a continuation of the first. |
| 8 | Serial log | `[ble] no resume for 30 min: stream stopped` about 30 minutes after the phone went away, then the new recording starts normally. |

### If a check fails

| Check | What it means and what to do |
|---|---|
| 1: line says `no pkring partition` | The box was not flashed with the whole image. Flash it again with the web flasher (section 6). |
| 1: no line at all | The firmware is an old one, or the serial monitor opened too late. Press RST again with the monitor open. |
| 1: free heap below 60,000 | Write the number down and tell the developer. Do not go on to checks 3 to 7 until it is looked at. |
| 2: fails | Same advice as section 8: closer, Chrome in front, battery saver off. If it only fails with this firmware, tell the developer: the firmware changed and the page did not. |
| 3: a gap or two runs | The app did not ask the box to send again, or asked too late. Note whether the log shows `resume from`. If it does not, it is the app (part 3). If it does and there is still a gap, tell the developer. |
| 4, 4a or 5: a `[imu] FIFO loss` line (the app then shows a gap too) | **Write down the numbers and send them to the developer**: the length of the drop, the exact log lines with their text, how many gaps the app shows, how long catch-up took. The firmware design is revisited then (flash erasing too slowly for the sensor's small memory is the likely cause), as the design says. |
| 4, 4a or 5: a gap, **no** `[imu] FIFO loss` line, and the box's `dropped` count in the app is 0 | The box did not keep samples it had already sent, so the phone could not ask for them again. This is not slow flash: it is a fault in the firmware. Report it with the length and kind of the drop (Bluetooth off or walking away), the size of the gap and the log. |
| 4, 4a or 5: a gap, **no** `[imu] FIFO loss` line, and `dropped` is above 0 | The box lost samples it had stored (a flash write failed, or it held less than it should). Send the same numbers. |
| 4 or 5: the longest sector erase is 100 ms or more, without a `FIFO loss` line | Recording at 400 Hz is fine up to about 180 ms. Send the number to the developer: 800 Hz must not be used with this board until the firmware is changed. |
| 5: the backlog number stands still for 5 seconds or more during catch-up, with the link still connected | The stream is crowding out the box's once-a-second report. Send the log, the phone model and how long the number stood still. |
| 5a: Stop does nothing, or takes much longer than 2 seconds | The same crowding, this time of the phone's command. Note whether `[cmd] stop` appears in the log and when, and send that. |
| 5: catch-up takes much more than 2 minutes | Send the time and the phone model to the developer. Check the phone is within 1 m and the app is in front. |
| 6: no gap, or a much larger or smaller gap | Send the length of the drop and the gap the app shows. |
| 7: it shows 1 run with a hole, or the app does not continue | Repeat once. If it happens again, tell the developer what the app showed. |
| 8: no `stream stopped` line | Send the log. Most likely the phone connected again by itself and asked for the stream, which is fine. |

A `[cmd] dropped: its connection is gone` line right after a reconnect, with
the app still showing "waiting" a second later, can happen: the app should
send `resume` again. If it does not, tell the developer.

## 9. Mounting on the bell

Do this only after the bench tests and the soak test pass.

### Where it goes

On the **front flat face** of the bell, the circular "32KG" plate (about 10 cm
across), on the side that faces you at the hike (the backswing start). Why
there: it is the one place that is away from the handle window and from the
forearm contact for either hand.

### Dummy-box clearance test (do not skip)

Finding out after the build that the box is in the way is annoying. Test
first:

1. Use the real box, still empty (or a cardboard dummy of the same size).
2. Tape it centred on the front face with painter's tape (removes cleanly).
3. Do a few easy swings and snatches with each hand, slowly at first, and
   watch for:
   - the forearm brushing the box;
   - the bell hitting your thighs or hips on the way back;
   - the box touching anything at the top of the snatch.
4. Adjust the position until nothing touches. Mark the final spot with a
   pencil dot.

### Build the box

Where each part goes, to scale, with a hole map for a small perfboard that
carries the diodes, the transistor and the resistors:
[layout.svg](layout.svg) (redrawn and checked against the wiring table by
`python docs/hardware/make_layout.py`). The build sheet draws the same board
hole by hole, one stage per picture (`python docs/hardware/make_sheet.py`
redraws those from the same hole map).

![Box layout](layout.svg)

A flat 50 × 50 mm box with a clear lid, 15 mm high. A thin **steel plate**
lies inside on the floor; the magnets sit in holes cut through the floor, so
they touch the plate on the inside and poke out underneath.

1. **Plate and magnets.** Cut one 10 × 10 mm hole in the box floor per magnet.
   Roughen and degrease the surfaces. Put the plate inside, drop the magnets
   into the holes so they stick to it, then pour a layer of epoxy on the
   outside of the floor, **flush with the magnets**: it glues them in and
   gives a grippy, non-slip face against the bell. Several magnets grip
   better if neighbours alternate north and south. Let it cure fully (24 h
   for most epoxies even if the label says 5 minutes).
2. **Rigid sensor board.** Fix the BMI160 board **rigidly** to the plate,
   **parallel to it**, components facing up. Put one layer of Kapton tape on
   the plate where the board goes, so no solder joint touches metal, then
   bed the board in epoxy. **No foam, no tape cushion**: any flex between
   sensor and bell shows up as noise. The reason it must be parallel is that
   one of the sensor's axes then points straight out of the bell's face,
   which the analysis relies on. It does not matter how the box is rotated on
   the face; the app handles that at the start of every session. The magnets
   do not disturb the BMI160: it has no compass.
3. **C3** near the lid, components up, so its LED shows through the lid and
   its USB socket lines up with a cutout in the side wall. Keep its
   **antenna end** (the end opposite the USB socket) clear of the plate, the
   battery and the other boards as much as you can: metal right against the
   antenna shortens the Bluetooth range.
4. **TP4056** near the lid too, so its charging LED is visible. The **slide
   switch** and, if you fit it, the **breakout** go in cutouts in the side
   wall (small holes you make with a hobby knife or rotary tool).
5. **Battery** flat on the plate with a layer of Kapton or thin foam tape
   under it, away from any sharp edge and from the 22 Ω bundle, which gets
   warm while charging.
6. Cover bare solder joints and the underside of the boards with Kapton tape
   so nothing shorts against the plate or anything else. Label the switch
   positions on the outside: "**ON**" and "**OFF / CHARGE**".

### On the bell

1. If the raised lettering of the "32KG" plate stops the box sitting flat,
   put a **thin rubber pad** between magnets and bell so it grips without
   rocking.
2. Before the first session, pull on the box with your hand sideways and
   upwards: it should not slide. If it slips, add a strip of VHB double-sided
   tape as a backup, or a strap.

Check the box after the first few sessions, and tape the cutouts if you see
any wobble.

## 10. Enabling GitHub Pages (one-time)

The flasher page and the record page are served from GitHub Pages. This is a
one-time setup in the repository settings:

1. On GitHub, open the repository, **Settings**, **Pages**.
2. Under **Build and deployment**, set **Source** to **GitHub Actions**.
3. The site is built and published from the **`main` branch**. If this
   milestone's work is still on another branch, merge it into `main` first;
   the publishing workflow ("Deploy Pages") runs automatically on every push to
   `main`. You can watch it under the **Actions** tab. A green tick means the
   site is live.
4. After the first successful run the pages are at
   - <https://matias-ceau.github.io/power-kettle/flash.html>
   - <https://matias-ceau.github.io/power-kettle/record.html>

   It can take a minute or so after the workflow finishes before they load.

## 11. Troubleshooting

| Symptom | Likely cause and fix |
|---|---|
| The serial log shows `[boot] Power Kettle` again in the middle of a session, on USB power, perhaps after `Task watchdog got triggered` | The firmware hung for 5 seconds and restarted itself. The recording goes on as a second run. Send the log to the developer. |
| Nothing happens when switched on (USB unplugged), no LED | Battery flat or not connected: check OUT+ to OUT− (0 V on a new board until a charger has been plugged in once). Then follow the chain with the switch ON: switch output (battery voltage), C3 5V (about 0.3 V less), C3 3V3 (about 3.3 V). The first place the voltage is missing is the fault. If all the voltages are there but the LED is dark, the firmware is not on the C3 yet (section 6); if it is, press RST. |
| LED keeps restarting or the connection drops on battery, fine on USB | Battery below about 3.5 V: charge it. If it happens on a full battery, D1 is dropping too much (use a 1N5817 or 1N5819, not an ordinary 1N400x), or a thin or long battery wire is sagging. A 100 µF or larger capacitor across C3 5V and GND can help. |
| Battery drains fast with the switch ON, TP4056 LED lit without a cable | The transistor is not switching off, so the battery is feeding the charger. Check the S8550's leg order, that D2's stripe points away from the switch, and that the 220 Ω goes to the sense point (D2's striped end). |
| Does not charge (switch OFF, cable in the C3) | The transistor is not switching on: check the 2.2 kΩ from the sense point to ground, and the leg order. Check TP4056 IN+ to OUT−: it should read about 4 V or more while charging. |
| Gauge glows while charging with the switch OFF | D2 is missing or the wrong way round. |
| Does not charge through the breakout | A USB-C to USB-C cable: the 4-pad breakout cannot ask a USB-C charger for power. Use a USB-A to USB-C cable, or the C3's own socket. |
| TP4056's LED flickers while charging | Normal with a low cell (below about 3.6 V): the chip is running into the 22 Ω limit. It steadies as the cell fills. |
| The cell gets warm while charging, or the voltage across the resistor bundle is above 2.2 V | Unplug. Check the cable is in the C3 (or the breakout) and not in the TP4056's own socket, and that the bundle measures about 7 Ω. |
| Charging LED never shows "full" | Check the switch is OFF. If it has not finished after 7 h, unplug: the cell is nearly full anyway; tell me. |
| C3 not listed in the flash dialog | Charge-only USB cable: use another. Or the cable is in the breakout, which carries no data. Or hold BOOT while plugging in. |
| LED blinks fast | Low battery: the reading fell below 3500 mV. Low battery overrides "solid when connected", so it blinks fast even while connected, until the reading is back above 3600 mV. Charge the battery (switch OFF, cable in). |
| LED blinks slowly, phone cannot find "PowerKettle" | Bluetooth and location off on the phone; another phone is already connected; or you are not using Chrome. |
| Bluetooth range is short or the link drops | The C3's antenna end is against metal or the battery. Move it towards the lid and away from the plate. |
| Record page says no Web Bluetooth | Use Chrome on Android (not Firefox, not an in-app browser). |
| Record page does not open without internet | The phone only has its copy after the page has been opened once with internet, in Chrome on that phone. Open it once with internet. Clearing Chrome's data for the site removes the copy until the next visit with internet. |
| The page looks old after an update | The server did not answer within 3 seconds, so the page opened from the phone's copy. Open it once more with a good connection. |
| Rate far from 400 Hz, or no samples | Sensor not talking. See next row. |
| Serial log says chip ID failure (retries every second) | BMI160 not found at either address. Check SDA/SCL are not swapped, 3V3 and GND are connected, **SAO is tied** to GND (or to 3V3) and not left open, **CS is high**, and no solder bridges. |
| Samples stop climbing for a second or two during a recording, then go on with a gap | The sensor lost power or its data wires for a moment and the firmware restarted it (serial log: `[imu] no data while streaming`). A loose BMI160 wire: resolder and strain-relieve it. |
| Panel turns red: "No data" | The box is connected but no samples have arrived for 3 seconds. Phone far away: move closer and it clears by itself. Phone close and it stays red: the sensor is not answering (serial log: `[imu] no data while streaming` again and again, or `[cmd] start ignored: IMU not available`). Tap Stop & save, switch the box off and on, connect again. If it comes back, check the BMI160 wires as in the chip ID row above. |
| Battery mV reads 0 | Divider not connected to OUT+ or GPIO4, or a broken resistor joint. |
| Battery mV reads about double or half | Check both resistors are really 100 kΩ and the midpoint goes to GPIO4. |
| Soak test noise well above the expected values | Check for a loose ground wire, or add a 10 µF capacitor across the BMI160's 3V3 and GND. |
| Gaps in a recording | Phone too far, Chrome in the background, battery saver on. `python -m powerkettle info FILE` ends with a timeline that tells them apart: a gap just after `hidden` means the screen was locked or Chrome was in the background; a gap with nothing near it means distance. |
| Panel turns amber: "Link lost, retry N" | The phone lost the box: too far away, box switched off, or battery empty. While a recording runs the page keeps trying for as long as it takes and carries on by itself (a new run in the file; the seconds in between are missing). |
| The page was reloaded or Chrome closed in the middle of a clip | Open the record page again. It offers "A recording started ... was not saved" with **Save it**: the clip up to about the last second before the mishap. |
| Device resets or disconnects when moved | Loose wire or solder joint. Strain-relieve the wires. |
