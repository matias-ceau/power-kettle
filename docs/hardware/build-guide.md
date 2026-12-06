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
- a **LiPo battery** with a **TP4056** charger board, a **slide switch** and a
  small **5 V boost** board.

The box does no analysis. It just sends raw numbers; the phone saves them and
a Python program analyses them later.

How it behaves:

| Switch | What happens |
|---|---|
| **ON** | The device runs from the battery. A USB cable plugged in now does **not** charge. |
| **OFF** | The device is off. Plug a USB cable into the C3 and the battery charges; the C3 runs from the cable, so you can flash it at the same time. |

One USB port does everything: the socket on the C3 itself. If that socket is
hard to reach in your box, a USB-C breakout on the side can be added as a
second, power-only charge port.

Power path when running: LiPo, TP4056 (it also cuts the battery off if it gets
too empty), slide switch, boost (battery 3.0 to 4.2 V up to a steady 5 V), a
diode, the C3's **5V** pin. The C3's own regulator turns that into 3.3 V,
which also powers the sensor.

## 2. Parts and tools

Everything in this list is in the `hardware` inventory except the box, the
magnets, the steel plate and the epoxy.

| Part | Notes |
|---|---|
| ESP32-C3 SuperMini | Bluetooth 5, USB-C (charging, flashing and serial log). Has an onboard 3.3 V regulator fed from its 5V pin. |
| BMI160 breakout (purple GY-BMI160) | The motion sensor. |
| LiPo cell, **Liter 602535** (3.7 V, 2.22 Wh, which is 600 mAh) | About 5 to 6 h of streaming (the soak test measures yours). |
| TP4056 charger module, 4.2 V 1 A, **with protection** | The protected version has **two extra small chips next to the TP4056 chip, marked DW01A and 8205A**, and 6 solder pads: **IN+**, IN− (not used), **B+, B−** (battery), **OUT+, OUT−** (load). The plain 4-pad one has no over-discharge protection; do not use it. Its own USB-C socket is **not used**. |
| **3 × 22 Ω** resistors, quarter-watt | Wired side by side (in parallel) in the wire that feeds the charger. They are a bottleneck: see "Charge current" in section 3. |
| Small **5 V boost** board | Battery voltage up to 5 V for the C3's 5V pin. Any small board that starts from 3 V or less and gives at least 200 mA. If you use an adjustable one (XL6009 type), set it to **5.0 V and measure it before connecting the C3**: those can output far more than the C3 survives. |
| Slide switch, 3 pins | Battery on/off. Only the middle pin and one outer pin are used. |
| **S8550** transistor (PNP, TO-92) | Lets USB power reach the charger only while the boost is off. A BC327 also works, but its legs are in the opposite order. |
| **1N5819** diode (1N5817 also works) | Between the boost and the C3. |
| 220 Ω and 2.2 kΩ resistors | For the transistor. |
| 2 × 100 kΩ resistors | Battery voltage divider. |
| USB-C female breakout, 4 pads (optional) | A second charge port on the side of the box. Power only: V and G are used, D+ and D− stay empty. |
| 100 Ω resistor (test only) | A dummy load to check the boost before it meets the C3 (section 5, step 4). It gets hot within seconds; that is normal. |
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

> **To charge: switch OFF, then plug the cable into the C3.**
> With the switch ON the cable powers the C3 but does not charge.
>
> **Never plug a charger into the TP4056's own USB-C socket.** It would bypass
> the three 22 Ω resistors and charge the cell at 1 A, well over what it
> tolerates. Fill that socket with hot glue or tape it over.

![Wiring diagram](wiring.svg)

Plain-text version of the same wiring (if the picture does not display, open
[wiring.svg](wiring.svg) directly):

| From | To | Why |
|---|---|---|
| LiPo | TP4056 **B+** / **B−** | Battery connects to the charger board's battery pads. **B− is NOT ground.** Only the battery's negative wire goes to B−; the ground of the circuit is **OUT−**. B− is the unprotected battery side: anything else connected to it bypasses the protection chip. |
| TP4056 **OUT+** | slide switch → boost **IN+** | The switch cuts power to everything after it. |
| 4-LED battery gauge **+** / **−** (optional) | switch output (same point as boost **IN+**) / GND | Wired after the switch so it is lit only when ON and drains nothing when OFF. Not straight on the battery: an always-lit gauge would empty the cell in days. Mount it under the clear lid next to the TP4056, away from the C3's antenna end. |
| TP4056 **OUT−** | boost **IN−** | Ground. |
| boost **OUT+** (5 V) | 1N5819 → C3 **5V** (stripe at the C3 end) | The C3's own regulator makes 3.3 V from it. The diode stops USB power from reaching the boost's output. **Measure the boost output before making this connection** (section 5, step 4). |
| boost **OUT−** | C3 **GND** | Ground. |
| C3 **5V** | S8550 **emitter** | The 5V pin is also where the power from a USB cable in the C3 arrives. |
| S8550 **collector** | three 22 Ω in parallel → TP4056 **IN+** | The charger's supply, current-limited by the resistors. |
| S8550 **base** | 220 Ω → boost **OUT+** (the boost side of the diode) | While the boost runs, its 5 V holds the transistor off. |
| boost **OUT+** (the boost side of the diode) | 2.2 kΩ → GND | With the boost off, this pulls the base low and the transistor conducts. |
| C3 **3V3** | BMI160 **3V3** | Powers the sensor from the C3's regulator. Use the board's **3V3** pin, not its VIN pin (VIN goes through the breakout's own regulator, which we skip). |
| C3 **GND** | BMI160 **GND** | Common ground. |
| C3 **GPIO6** | BMI160 **SDA** | I²C data line (the two-wire bus the sensor talks over). |
| C3 **GPIO7** | BMI160 **SCL** | I²C clock line. Runs at 400 kHz. |
| C3 **GPIO3** | BMI160 **INT1** | Sensor taps this pin when 20 new samples are ready. |
| TP4056 **OUT+** (before the switch) → 100 kΩ → C3 **GPIO4** → 100 kΩ → GND | divider, see diagram | Battery voltage sensing. The C3's ADC (analogue-to-digital converter, the part that measures voltage) can only measure about 0 to 2.5 V in the mode the firmware uses, so two equal resistors halve the battery's 3.0 to 4.2 V. The firmware doubles the reading. |
| BMI160 **CS** | 3V3 (high) | Tells the sensor to use I²C rather than SPI. |
| BMI160 **SAO** (sometimes labelled SDO) | GND (low) | Selects I²C address 0x68, which is what the firmware expects. |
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
- **Charging never happens under load.** With the switch OFF, the C3 runs
  from the cable, not from the battery. With the switch ON, the transistor
  keeps the charger disconnected.
- **The optional breakout** has no CC resistors, so a charger with a USB-C
  socket will not power it: use a **USB-A to USB-C** cable there. The C3's
  own socket works with any cable. Never have cables in both at once.
- The divider taps **OUT+ before the switch**. On a protected TP4056, OUT+ is
  electrically the same wire as B+ (the battery positive), so the reading is
  the true battery voltage. It draws about 20 µA all the time, even with the
  switch off, which is why you should not leave the battery for months
  without charging.
- **Low battery.** The boost keeps the 5 V steady almost until the battery is
  empty, so the device keeps working well below the point where a LiPo should
  be recharged; the TP4056's protection only cuts it off at about 2.5 V, which
  is hard on the cell. So: when the LED blinks fast or the app says "Low
  battery" (below 3.5 V), stop and charge. Do not leave the device switched
  on overnight.
- **BOOT button.** Holding the C3's BOOT button for 1.5 s puts the C3 to
  sleep (LED dark); the RST button, or the slide switch off and on, wakes it.
  You do not need this: the slide switch is the power switch.
- The boost switches at high frequency, which can add electrical noise; the
  C3's regulator after it smooths most of that out. Keep the boost at the far
  end of the box from the sensor if you can. The soak test (section 8)
  measures the sensor's noise at rest, so you will see if it matters.

## 4. Before you solder: check the BMI160 pin labels

BMI160 breakout boards from different sellers label pins slightly differently,
and some already have CS or SAO tied to something on the board, either by a
tiny resistor or by a hard connection. Check yours first. Two small settings
matter:

- **CS** (chip select). The BMI160 decides at power-up whether to talk I²C or
  SPI based on CS. For I²C, **CS must be high** (3.3 V).
- **SAO / SDO**. This sets the I²C address: **low = 0x68** (what the firmware
  uses), high = 0x69.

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
   - **SAO**: same logic mirrored. Hard-connected to 3V3 gives address 0x69,
     which the firmware will not find ("chip not found"); cut that tie. If it
     is already tied (hard or by a resistor) to GND, nothing to do. If it is
     open to both, add a jumper from SAO to GND. Never add a jumper to a rail
     the pin is hard-tied to the other rail of.
5. Check the labels against the wiring table in section 3. The diagram uses
   the names SDA, SCL, INT1, CS, SAO. If your board prints something different
   for any of them, trust the silkscreen and look the board up.

## 5. Build order

Three principles:

- **Solder the wires onto the TP4056 before the battery goes on.** Once the
  battery is attached, OUT+ and B+ are always live.
- **Switch OFF and no USB cable while soldering**, every time.
- Test each stage before the next one hides it. In particular, **the boost's
  output is measured before it ever touches the C3.**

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
3. **OUT−**: a black wire (to the boost's IN−).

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

### Step 4: switch and boost, then measure (no C3 yet)

*Switch OFF while soldering.*

1. Solder the slide switch into the red OUT+ wire (the middle pin and one
   outer pin). Cover the joints with heat-shrink.
2. Switch side of the red wire to the **boost IN+**; the black OUT− wire to
   the **boost IN−**.
3. If your boost board has voltage jumpers or a trimmer, set it to **5 V**.
4. Solder a wire to **boost OUT+** and a black wire to **boost OUT−**, long
   enough to reach the C3. Leave their ends **free and apart** for now.
5. **Measure.** Switch **ON**: boost OUT+ to OUT−, **4.9 to 5.3 V**.
6. **Load test.** Hold the **100 Ω** resistor across the boost's OUT+ and
   OUT− wires (it draws about 50 mA, about what the device uses) and measure
   again: still **4.75 V or more**. It gets hot within a few seconds; that is
   normal. Remove it.
7. Switch **OFF**.

**If the boost output is above 5.5 V, stop: do not connect it to the C3.**
The C3's regulator is rated for about 6 V at most. Tell me the numbers either
way.

### Step 5: the C3, the diode and the transistor

*Switch OFF, no USB cable.*

1. **Boost OUT+** wire → the **1N5819** → C3 **5V** pad, with the diode's
   **stripe at the C3 end**. **Boost OUT−** → a C3 **GND** pad.
2. On the **boost side** of the diode (the end without the stripe), add two
   resistors: **2.2 kΩ** to ground (a C3 GND pad or the boost's OUT−), and
   **220 Ω** to the S8550's **base** (middle leg).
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
2. Visual check: the boost's output goes through the diode to the C3's **5V**
   pad, not 3V3.

Then flash the firmware (section 6) and do the power-up checks (section 7)
with everything still loose on the desk. It is far easier to fix a wire now
than inside the box.

## 6. Flash the firmware

"Flashing" means copying the program onto the C3. You only do it once, or
again when the firmware is updated.

Flash with the switch **OFF**: the C3 runs from the cable and the battery
charges meanwhile. (With the switch ON it also works; it just does not
charge.)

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

For developers (needs PlatformIO and the repo checked out):

```bash
cd firmware && pio run -e c3 -t upload
```

## 7. First power-up checks

The C3's onboard LED has three modes: slow blink 1 Hz = advertising (waiting
for a phone), solid on = connected, fast blink 5 Hz = **low battery (below
3500 mV)**. Low battery **overrides** the other two: if the battery reads
below 3500 mV, the LED fast-blinks even while connected.

**Part A: charging (switch OFF, cable in the C3).** Right after flashing,
cable still in.

1. One LED on the **TP4056** shows charging (usually red), changing to
   another colour (usually green or blue) when full.
2. **Measure the charge current:** multimeter on DC volts across the 22 Ω
   bundle. The reading divided by 7.3 is the current in amps: expect **0.5 to
   2 V**, which is about 70 to 270 mA. **Above 2.2 V, unplug and tell me.**
3. After a few minutes the cell must not be warm at all. The resistor bundle,
   the transistor and the TP4056 chip may be warm.
4. Flip the switch **ON** with the cable still in: the TP4056's charging LED
   goes out within a second or so (the transistor has cut the charger off).
   Flip it back **OFF**: charging resumes. If the LED stays on with the
   switch ON, unplug and recheck the transistor's legs and its two resistors.

**Part B: C3 on USB.** Cable still in, switch either way.

5. **Record page connects.** On an Android phone with Bluetooth and location
   switched on, open Chrome and go to
   <https://matias-ceau.github.io/power-kettle/record.html>. Tap **Connect**,
   pick **PowerKettle**.
6. **Battery mV is plausible**: within about 50 to 100 mV of your multimeter
   reading at OUT+ to OUT−. While charging it reads higher than the resting
   battery; that is normal.
7. **Start recording** and watch the readouts for 10 to 20 seconds with the
   sensor lying still:
   - **Samples** keeps climbing.
   - **Rate (Hz)** settles at about **400** (anything within about 396 to 404
     is fine; the chip clock is up to about 1 % off by design and the analysis
     corrects for it).
   - **Gaps** stays at 0, **Runs** stays at 1, and **Dropped** stays at 0.
     (A Runs count above 1 means the Bluetooth link dropped and the page
     reconnected; data around each drop is lost.)
   - No "Bluetooth MTU too small" or "Device is not streaming" banner.
8. **Bluetooth packet size (serial log).** Open the serial monitor (see the
   end of this section) and connect the record page again. The log must show
   `[ble] mtu 247 -> 19 samples/packet` shortly after `[ble] connected`. A
   smaller MTU (for example `mtu 23 -> 1 samples/packet`) means the phone did
   not accept a larger packet size: the recording still works but sends far
   more, smaller packets; try another phone or update Chrome.

**Part C: on battery (USB unplugged).**

9. Unplug the cable, then **switch ON**: within a couple of seconds the LED
   blinks slowly (or fast, if the battery is below 3500 mV: charge it).
10. Measure C3 **5V** to **GND**: about **4.7 V** (the boost's 5 V minus the
    diode); C3 **3V3** to **GND**: about **3.3 V**. Measure TP4056 **IN+** to
    **OUT−**: **under 1 V** (the transistor is keeping the charger off).
11. Connect with the record page: LED solid, battery reading close to the
    multimeter at OUT+. Do one short recording (Start, wait 20 s, Stop &
    save), then check the file with `python -m powerkettle info FILE.pkraw`
    (see [recording-protocol.md](recording-protocol.md) for how to get it
    onto a computer). You want 1 run, about 400 Hz, 0 gaps.
12. Switch OFF: the LED goes out.

If the sensor is not found, the serial log shows the problem. Open the serial
monitor (`pio device monitor -b 115200` or any serial terminal at **115200
baud** on the C3's USB port). If the BMI160 is not detected it prints the chip
ID failure and retries every second. See troubleshooting.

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
numbers become the baseline. If the noise is clearly above them, the boost is
probably leaking switching noise into the sensor: move it away from the
BMI160, or solder a 10 µF capacitor between the BMI160's 3V3 and GND pins,
and repeat.

Also write down the **battery drop** (mV at start minus mV at end). A healthy
cell should lose only a small amount in 30 minutes (my expectation is a few
tens of mV, but this is a first measurement, so your number becomes the
baseline). A drop of 200 mV or more suggests an old cell or extra current
draw. Keep the numbers; they tell you the real runtime.

If it does not pass: more than 1 run means the phone and sensor disconnected;
gaps mean data was lost (phone too far away, Chrome in the background, battery
saver). Try again closer; if it keeps happening, tell me and bring the file.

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

A flat box with a clear lid, with a thin **steel plate** as its floor and the
magnets under the plate.

1. **Plate and magnets.** Roughen and degrease the surfaces, then epoxy the
   plate into the bottom of the box and the magnets under it (or let the
   magnets hold through the box floor, if it is thin). Several magnets grip
   better if neighbours alternate north and south. Let it cure fully (24 h
   for most epoxies even if the label says 5 minutes). The steel plate also
   keeps most of the magnets' field out of the box.
2. **Rigid sensor board.** Fix the BMI160 board **rigidly** to the plate,
   **parallel to it**, components facing up. Put one layer of Kapton tape on
   the plate where the board goes, so no solder joint touches metal, then
   bed the board in epoxy. **No foam, no tape cushion**: any flex between
   sensor and bell shows up as noise. The reason it must be parallel is that
   one of the sensor's axes then points straight out of the bell's face,
   which the analysis relies on. It does not matter how the box is rotated on
   the face; the app handles that at the start of every session. The magnets
   do not disturb the BMI160: it has no compass.
3. **Boost** at the far end from the sensor and as far above the magnets as
   the box allows. A strong magnet right next to the boost's coil can make it
   run hot or sag; the load test of section 5 repeated in the finished box
   tells you (still 4.75 V or more).
4. **C3** near the lid, components up, so its LED shows through the lid and
   its USB socket lines up with a cutout in the side wall. Keep its
   **antenna end** (the end opposite the USB socket) clear of the plate, the
   battery and the other boards as much as you can: metal right against the
   antenna shortens the Bluetooth range.
5. **TP4056** near the lid too, so its charging LED is visible. The **slide
   switch** and, if you fit it, the **breakout** go in cutouts in the side
   wall (small holes you make with a hobby knife or rotary tool).
6. **Battery** flat on the plate with a layer of Kapton or thin foam tape
   under it, away from any sharp edge and from the 22 Ω bundle, which gets
   warm while charging.
7. Cover bare solder joints and the underside of the boards with Kapton tape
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
| Nothing happens when switched on (USB unplugged), no LED | Battery flat or not connected: check OUT+ to OUT− (0 V on a new board until a charger has been plugged in once). Then follow the chain with the switch ON: boost IN+ (battery voltage), boost OUT+ (about 5 V), C3 5V (about 4.7 V), C3 3V3 (about 3.3 V). The first place the voltage is missing is the fault. If all the voltages are there but the LED is dark, the C3 may be asleep (BOOT was held): press RST. |
| C3 5V reads well below 4.5 V on battery | Boost not keeping up under load, a nearly empty battery, or the boost sitting too close to a magnet. |
| Battery drains fast with the switch ON, TP4056 LED lit without a cable | The transistor is not switching off, so the boost is feeding the charger. Check the S8550's leg order and that the 220 Ω goes to the boost side of the diode (the end without the stripe). |
| Does not charge (switch OFF, cable in the C3) | The transistor is not switching on: check the 2.2 kΩ from the boost side of the diode to ground, and the leg order. Check TP4056 IN+ to OUT−: it should read about 4 V or more while charging. |
| Does not charge through the breakout | A USB-C to USB-C cable: the 4-pad breakout cannot ask a USB-C charger for power. Use a USB-A to USB-C cable, or the C3's own socket. |
| TP4056's LED flickers while charging | Normal with a low cell (below about 3.6 V): the chip is running into the 22 Ω limit. It steadies as the cell fills. |
| The cell gets warm while charging, or the voltage across the resistor bundle is above 2.2 V | Unplug. Check the cable is in the C3 (or the breakout) and not in the TP4056's own socket, and that the bundle measures about 7 Ω. |
| Charging LED never shows "full" | Check the switch is OFF. If it has not finished after 7 h, unplug: the cell is nearly full anyway; tell me. |
| C3 not listed in the flash dialog | Charge-only USB cable: use another. Or the cable is in the breakout, which carries no data. Or hold BOOT while plugging in. |
| LED blinks fast | Low battery: the reading is below 3500 mV. Low battery overrides "solid when connected", so it blinks fast even while connected. Charge the battery (switch OFF, cable in). |
| LED blinks slowly, phone cannot find "PowerKettle" | Bluetooth and location off on the phone; another phone is already connected; or you are not using Chrome. |
| Bluetooth range is short or the link drops | The C3's antenna end is against metal or the battery. Move it towards the lid and away from the plate. |
| Record page says no Web Bluetooth | Use Chrome on Android (not Firefox, not an in-app browser). |
| Rate far from 400 Hz, or no samples | Sensor not talking. See next row. |
| Serial log says chip ID failure (retries every second) | BMI160 not found. Check SDA/SCL are not swapped, 3V3 and GND are connected, **SAO is low** (address 0x68), **CS is high**, and no solder bridges. |
| Battery mV reads 0 | Divider not connected to OUT+ or GPIO4, or a broken resistor joint. |
| Battery mV reads about double or half | Check both resistors are really 100 kΩ and the midpoint goes to GPIO4. |
| Soak test noise well above the expected values | Switching noise from the boost: move it away from the sensor, add a 10 µF capacitor across the BMI160's 3V3 and GND, or check for a loose ground wire. |
| Gaps in a recording | Phone too far, Chrome in the background, battery saver on. |
| Device resets or disconnects when moved | Loose wire or solder joint. Strain-relieve the wires. |
