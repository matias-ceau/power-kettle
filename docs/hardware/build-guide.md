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

A small box that sticks to the flat front face of the bell with a magnet.
Inside:

- a **BMI160** motion sensor (accelerometer plus gyroscope) that measures how
  the bell moves 400 times per second;
- an **ESP32-C3 SuperMini**, a thumb-sized computer with Bluetooth that reads
  the sensor and sends the numbers to your phone;
- a **LiPo battery** with a **TP4056** charger board and a small **5 V boost**
  board;
- a **push button** and an **indicator LED** on the box, and a separate
  **USB-C charge port**.

The box does no analysis. It just sends raw numbers; the phone saves them and
a Python program analyses them later.

How it behaves:

- **On / off:** press the button to wake the device; hold it for 1.5 s to
  switch it off. "Off" is a deep sleep of the C3. It never goes to sleep by
  itself: it stays on until you hold the button.
- **LED:** slow blink = waiting for the phone, solid = connected, fast blink =
  low battery, dark = off.
- **Charging:** a USB cable in the **charge port** (the separate USB-C
  breakout). While the charger is plugged in, two transistors cut the device
  off, so it cannot run while charging. Unplugging the charger powers it up
  again, awake: hold the button if you want it off.
- **Flashing:** a USB cable in the **C3's** own USB-C. It powers the C3 for as
  long as it is in, and it never charges the battery.

Power path when running: LiPo, TP4056 (it also cuts the battery off if it gets
too empty), boost (battery 3.0 to 4.2 V up to a steady 5 V), a diode, the C3's
**5V** pin. The C3's own regulator turns that into 3.3 V, which also powers
the sensor.

## 2. Parts and tools

Everything in this list is in the `hardware` inventory except the box, magnet
and epoxy.

| Part | Notes |
|---|---|
| ESP32-C3 SuperMini | Bluetooth 5, USB-C (flashing and serial log). Has an onboard 3.3 V regulator fed from its 5V pin. |
| BMI160 breakout (purple GY-BMI160) | The motion sensor. |
| LiPo cell, **Creative 520 mAh** (PL-433040, salvaged) | About 5 h of streaming if the cell were new; it is old, so expect less (the soak test measures yours). |
| TP4056 charger module, 4.2 V 1 A, **with protection** | The protected version has **two extra small chips next to the TP4056 chip, marked DW01A and 8205A**, and 6 solder pads: **IN+, IN−** (charger input), **B+, B−** (battery), **OUT+, OUT−** (load). The plain 4-pad one has no over-discharge protection; do not use it. Its own USB-C socket is **not used**: see the next two rows. |
| USB-C female breakout, 4 pads (**V, D+, D−, G**) | The charge port. Only V and G are used: D+ and D− are USB data lines, and this port carries no data. Flashing goes through the socket that is already on the C3 board, whose data lines are connected to the chip on the board itself. |
| **3 × 22 Ω** resistors, quarter-watt | Wired side by side (in parallel, 7.3 Ω together) between the charge port and the TP4056. They limit the charge current to about 270 mA at most, so the 1 A charger chip does not overload the small cell and its tiny resistor does not have to be changed. |
| Small **5 V boost** board | Battery voltage up to 5 V for the C3's 5V pin. Any small board that starts from 3 V or less and gives at least 200 mA. If you use an adjustable one (XL6009 type), set it to **5.0 V and measure it before connecting the C3**: those can output far more than the C3 survives. |
| **IRLZ44N** MOSFET (TO-220) | The switch that cuts the device off while charging. |
| **2N7000** MOSFET (TO-92) | Tells the IRLZ44N that a charger is plugged in. |
| **1N5819** diode (1N5817 also works) | Between the boost and the C3, so the C3's USB can take over when its cable is in. |
| 4 × 100 kΩ, 1 × 10 kΩ, 1 × 1 kΩ resistors | Battery divider (2 × 100 kΩ), transistor circuit (2 × 100 kΩ, 10 kΩ), LED (1 kΩ). |
| Push button (normally open) | On / off. |
| LED, 5 mm or 3 mm, any colour | Indicator on the box. |
| 100 Ω resistor (test only) | A dummy load to check the boost before it meets the C3 (section 5, step 5). It gets hot within seconds; that is normal. |
| Pot magnet, 20 to 25 mm, countersunk | Holds the box on the bell. Pull strength matters: about 30 N shear against about 7 N needed. |
| Small ABS project box, about 60 x 40 x 20 mm | No 3D printer needed. The IRLZ44N is bulky; bend its legs so it lies flat. |
| Two-part epoxy (5 to 30 min type) | For magnet and sensor board. |

Also: thin hookup wire (silicone, 26 to 30 AWG, red, black and a few other
colours), heat-shrink tubing or Kapton tape, a thin rubber pad or a steel
washer (see section 9), a **USB-A to USB-C cable** for charging, and masking
tape and a marker for labelling the two USB ports.

Tools: soldering iron with a fine tip, solder, flux, solder wick, wire cutters
and strippers, **multimeter** (resistance, continuity beep, DC voltage, mA),
tweezers, a USB **data** cable (not a charge-only cable) for flashing, and a
desktop or laptop with Chrome.

Safety with the LiPo: never short the two tabs together, never puncture or
bend the cell, never solder on it while it is connected to anything powered,
and keep the protected TP4056 in the circuit. This cell is old: do the first
few charges somewhere fireproof while you are around. If it ever gets hot,
swells or smells, disconnect it and stop using it.

## 3. Wiring

> **Two USB ports, two jobs.**
> **Charge port** (the breakout): charging only, with a **USB-A to USB-C**
> cable. The device is off while the charger is in.
> **C3 port:** flashing and the serial log only. It never charges the battery.
>
> **Never plug a charger into the TP4056's own USB-C socket.** It would bypass
> the three 22 Ω resistors and charge the cell at 1 A, about twice what it
> tolerates. Fill the socket with hot glue or tape it over.

![Wiring diagram](wiring.svg)

Plain-text version of the same wiring (if the picture does not display, open
[wiring.svg](wiring.svg) directly).

There are **two grounds** in this build. **OUT−** is the battery-side ground.
**GND** (circuit ground) is everything after the IRLZ44N: the boost's minus
pads, the C3's GND and whatever hangs on it. The IRLZ44N joins them when the
device may run and separates them while charging, so never connect GND to
OUT− or B− directly.

| From | To | Why |
|---|---|---|
| LiPo | TP4056 **B+** / **B−** | Battery connects to the charger board's battery pads. Only the battery's negative tab goes to B−. |
| Charge port **V** | three 22 Ω in parallel → TP4056 **IN+** | Charger power, current-limited by the resistors. |
| Charge port **G** | TP4056 **IN−** | Charger ground. |
| Charge port **V** (before the resistors) | 10 kΩ → 2N7000 **gate**; gate → 100 kΩ → **OUT−** | "A charger is plugged in" signal. The 100 kΩ keeps the gate low when nothing is plugged in. |
| 2N7000 **source** | **OUT−** | |
| 2N7000 **drain** | IRLZ44N **gate**; gate → 100 kΩ → **OUT+** | No charger: the 100 kΩ holds the IRLZ44N on. Charger in: the 2N7000 pulls the gate to ground and the IRLZ44N opens. |
| TP4056 **OUT−** | IRLZ44N **source** | Battery-side ground. |
| IRLZ44N **drain** | boost **IN−** | This is **GND**, the circuit ground. |
| TP4056 **OUT+** | boost **IN+** | Battery positive, straight through. |
| boost **OUT+** (5 V) | 1N5819 → C3 **5V** (stripe at the C3 end) | The C3's own regulator makes 3.3 V from it. With the diode, a cable in the C3's USB simply takes over and cannot push current back into the boost. **Measure the boost output before making this connection** (section 5, step 5). |
| boost **OUT−** | C3 **GND** | Circuit ground. |
| C3 **3V3** | BMI160 **3V3** | Powers the sensor from the C3's regulator. Use the board's **3V3** pin, not its VIN pin (VIN goes through the breakout's own regulator, which we skip). |
| C3 **GND** | BMI160 **GND** | Circuit ground. |
| C3 **GPIO6** | BMI160 **SDA** | I²C data line (the two-wire bus the sensor talks over). |
| C3 **GPIO7** | BMI160 **SCL** | I²C clock line. Runs at 400 kHz. |
| C3 **GPIO3** | BMI160 **INT1** | Sensor taps this pin when 20 new samples are ready. |
| TP4056 **OUT+** → 100 kΩ → C3 **GPIO4** → 100 kΩ → **GND** | divider, see diagram | Battery voltage sensing. The C3's ADC (analogue-to-digital converter, the part that measures voltage) can only measure about 0 to 2.5 V in the mode the firmware uses, so two equal resistors halve the battery's 3.0 to 4.2 V. The firmware doubles the reading. |
| C3 **GPIO5** | push button → **GND** | On / off. The firmware turns on the pin's internal pull-up; no resistor needed. It must be one of GPIO0 to GPIO5: only those can wake the C3 from sleep. |
| C3 **GPIO10** | 1 kΩ → LED long leg; LED short leg → **GND** | Indicator LED on the box. |
| BMI160 **CS** | 3V3 (high) | Tells the sensor to use I²C rather than SPI. |
| BMI160 **SAO** (sometimes labelled SDO) | GND (low) | Selects I²C address 0x68, which is what the firmware expects. |

**Transistor legs.** Hold the part with its flat or printed side facing you
and the legs pointing down. Left to right:

- **IRLZ44N:** gate, drain, source. The metal tab is also the drain: wrap the
  tab in Kapton tape so it cannot touch anything.
- **2N7000:** source, gate, drain.

Check the markings on your parts against a datasheet if they look different.

Pins to leave alone: **GPIO2, GPIO8, GPIO9**. These are "strapping" pins that
the C3 reads at power-up to decide how to boot, so loads on them can stop it
starting. GPIO8 is the onboard LED, which blinks along with the indicator LED.
GPIO9 is the onboard BOOT button; holding it also switches the device off,
which is handy on the bench, but it cannot wake it.

Notes:

- **Charging through a USB-C to USB-C cable will probably not work.** A
  charger with a USB-C socket only switches its power on when it sees two
  small resistors on the port's CC pins, and a 4-pad breakout does not bring
  those pins out. A resistor between D+ and D− does not help; leave them
  empty. A **USB-A to USB-C** cable (from any USB-A charger, power bank or
  computer) always works. If your breakout happens to have two tiny resistors
  marked 512 on it, it already has the CC resistors and C-to-C works too.
- **Charge current.** The TP4056 is set for 1 A, too much for a 520 mAh cell.
  All of the charge current has to pass through the three 22 Ω resistors, so
  it cannot exceed (5 V − battery voltage) ÷ 7.3 Ω: about 270 mA with an empty
  cell, about 150 mA for most of the charge. A full charge takes roughly 4 h.
  The resistors get warm; keep them off the cell. The charger's LED may
  flicker while the cell is low (below about 3.6 V): that is the chip running
  into the limit, and the current stays capped.
- **Off is a sleep, not a disconnect.** With the device off, the boost still
  idles and the C3 sleeps, so the battery drains slowly. Section 7 measures
  how slowly. On top of that the divider and the gate resistor draw about
  20 µA all the time.
- **Low battery.** The boost keeps the 5 V steady almost until the battery is
  empty, so the device keeps working well below the point where a LiPo should
  be recharged; the TP4056's protection only cuts it off at about 2.5 V, which
  is hard on the cell. So: when the LED blinks fast or the app says "Low
  battery" (below 3.5 V), stop and charge. The device does not switch itself
  off: if you leave it on, it runs until the protection cuts in.
- **Both cables in at once** is harmless. The C3 runs from its own cable and
  the battery charges.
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
  battery is attached, OUT+ and B+ are always live, and there is no switch to
  turn them off.
- **Unplug every USB cable before soldering**, and work on one wire at a
  time, covering each finished joint.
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

### Step 2: charge port and pre-wiring (still no battery)

*No battery.* Soldering is easier while the board is dead. Use wires long
enough to reach where each part will sit in the box.

1. Twist the legs of the **three 22 Ω** resistors together at each end, so
   they sit side by side, and solder each end. Measure across the bundle:
   about **7 Ω**.
2. Charge port **V** → one end of the bundle; other end → TP4056 **IN+**.
   Cover the bundle with heat-shrink.
3. Charge port **G** → TP4056 **IN−**.
4. A second, thin wire on the charge port's **V** pad (for the 2N7000, step 4).
   Leave its end free.
5. **OUT+**: a red wire (to the boost), plus one leg of each of two
   **100 kΩ** resistors (one for the battery divider, one for the IRLZ44N
   gate). Cover the joint, leaving the resistors' other ends free.
6. **OUT−**: two black wires (IRLZ44N source, 2N7000 source) and one leg of a
   third **100 kΩ** (2N7000 gate).
7. **Charger check.** Plug a **USB-A to USB-C** cable into the charge port.
   Measure TP4056 **IN+** to **IN−**: about 5 V. One of the board's LEDs may
   light. Unplug.

### Step 3: attach the battery

1. Find the cell's **+** and **−** tabs. With a multimeter on DC volts, red
   probe on the tab you think is +: you should read about 3.3 to 4.2 V with a
   **positive** sign. A negative sign means you have them the wrong way round.
2. One of the two tabs is aluminium, and ordinary solder does not stick to
   aluminium. Solder to the **nickel strip** that is still welded onto each
   tab, never to the bare tab or the cell itself, and be quick: two seconds,
   then let it cool.
3. Cover the **−** strip with Kapton tape, then solder a red wire from the
   **+** strip to **B+**. Only then uncover the − strip and solder a black
   wire from it to **B−**. Keep the iron tip away from the neighbouring pad:
   B+ and B− are close together, and a short across the cell is dangerous.
   From now on the red OUT+ wire and the resistors on it are live: keep their
   free ends taped until you solder them.
4. Measure between **OUT+** and **OUT−**: the battery voltage (3.3 to
   4.2 V). 0 V here is normal on some protected boards until a charger has
   been connected once.
5. **Charge test.** Plug the USB-A to USB-C cable into the **charge port**.
   One LED on the TP4056 should show charging (usually red), changing to
   another colour (usually green or blue) when full.
   **Measure the charge current:** multimeter on DC volts across the resistor
   bundle. The reading divided by 7.3 is the current in amps: expect **0.7 to
   2 V**, which is about 100 to 270 mA. **Above 2.2 V, unplug and tell me.**
   After a few minutes the cell must not be warm at all; the resistors and
   the TP4056 chip may be warm.

### Step 4: the two transistors

*USB unplugged.*

1. **2N7000.** Source → the black **OUT−** wire. Gate → the free end of the
   100 kΩ that is on OUT−, and → **10 kΩ** → the thin wire from the charge
   port's **V**. Drain → a short wire to the IRLZ44N gate.
2. **IRLZ44N.** Source → the other black **OUT−** wire. Gate → the wire from
   the 2N7000 drain, and → the free end of one of the 100 kΩ on **OUT+**.
   Drain → a black wire: this is **GND** from here on.
3. **Test.** Measure from **OUT+** to the IRLZ44N **drain** wire:
   - no charger: the **battery voltage**;
   - charger plugged into the charge port: **near 0 V** (the meter may show
     a small drifting value; anything under 0.5 V is fine).
   If the two readings are the same, recheck the transistor legs.

### Step 5: the boost, then measure (no C3 yet)

*USB unplugged. The boost becomes live the moment both of its input wires are
on, so solder IN+ last.*

1. If your boost board has voltage jumpers or a trimmer, set it to **5 V**.
2. The IRLZ44N **drain** wire (GND) → boost **IN−**. Then the red **OUT+**
   wire → boost **IN+**.
3. Solder a wire to **boost OUT+** and a black wire to **boost OUT−**, long
   enough to reach the C3. Leave their ends **free and apart** for now.
4. **Measure:** boost OUT+ to OUT−, **4.9 to 5.3 V**.
5. **Load test.** Hold the **100 Ω** resistor across the boost's OUT+ and
   OUT− wires (it draws about 50 mA, about what the device uses) and measure
   again: still **4.75 V or more**. It gets hot within a few seconds; that is
   normal. Remove it.
6. Plug the charger into the charge port: the boost output drops to **0 V**.
   Leave the charger in for the next steps: it keeps everything after the
   IRLZ44N dead while you solder.

**If the boost output is above 5.5 V, stop: do not connect it to the C3.**
The C3's regulator is rated for about 6 V at most. Tell me the numbers either
way.

### Step 6: the C3 connections

*Charger plugged into the charge port (device side dead).*

1. **Boost OUT+** → the **1N5819** → C3 **5V** pad, with the diode's
   **stripe at the C3 end**. **Boost OUT−** → a C3 **GND** pad.
2. The divider: solder the free end of the remaining 100 kΩ on OUT+ to one
   end of the fourth 100 kΩ. Solder the other end of that one to a C3 **GND**
   pad. Solder a short wire from the **junction between the two resistors**
   to **GPIO4**. Cover each bare joint so nothing shorts.
3. Push button: one side → **GPIO5**, the other → C3 **GND**.
4. LED: **GPIO10** → **1 kΩ** → the LED's long leg; short leg → C3 **GND**.
5. **Do not** connect anything to GPIO2, GPIO8 or GPIO9.

### Step 7: the sensor

*Charger still plugged into the charge port.*

1. Decide on the CS / SAO wires from your section 4 notes.
2. Solder C3 **3V3** to BMI160 **3V3**, GND to GND, **GPIO6 to SDA**,
   **GPIO7 to SCL**, **GPIO3 to INT1**.
3. Add the CS-to-3V3 and SAO-to-GND jumpers only if your section 4 notes say
   so.
4. Check the I²C wires have not swapped: SDA is GPIO6, SCL is GPIO7.

### Step 8: checks before the first power-up

*Charger still plugged into the charge port.*

1. Multimeter in continuity mode: no solder bridges between neighbouring pads
   (SDA to SCL should not beep). C3 **5V** to **GND** and C3 **3V3** to
   **GND** should not beep (the meter may chirp for an instant as capacitors
   charge; a steady beep is a short).
2. Visual check: the boost's output goes through the diode to the C3's **5V**
   pad, not 3V3, and every ground wire after the IRLZ44N goes to GND, none of
   them to OUT−.

Then flash the firmware (section 6) and do the power-up checks (section 7)
with everything still loose on the desk. It is far easier to fix a wire now
than inside the box.

## 6. Flash the firmware

"Flashing" means copying the program onto the C3. You only do it once, or
again when the firmware is updated.

There is nothing to switch first: plug the cable into the **C3's** USB-C and
the C3 runs from it, whether the device was on, off or charging.

1. Use **desktop Chrome or Edge** (Safari, Firefox and Android Chrome do not
   work for this). The page needs the firmware to be published first; see
   [section 10](#10-enabling-github-pages-one-time).
2. Plug the **C3** into the computer with a USB **data** cable.
3. Open <https://matias-ceau.github.io/power-kettle/flash.html>.
4. Click **Install**, pick the C3 in the list that pops up (it often appears
   as "USB JTAG/serial debug unit" or "ESP32-C3"), and confirm. It takes about
   30 s. Wait for "Installation complete".
5. If the C3 does not show up in the list: it may be asleep, so press the
   power button once. If it still does not show, unplug it, **hold the BOOT
   button** (tiny button on the board), plug it back in while holding it,
   release, then try again.

**Updating the firmware later:** same thing. The C3's port is only needed for
this, so it does not have to be reachable from outside the box; open the box
for the rare update.

For developers (needs PlatformIO and the repo checked out):

```bash
cd firmware && pio run -e c3 -t upload
```

## 7. First power-up checks

The indicator LED (and the C3's onboard LED, which does the same) has three
modes: slow blink 1 Hz = advertising (waiting for a phone), solid on =
connected, fast blink 5 Hz = **low battery (below 3500 mV)**. Low battery
**overrides** the other two. Dark = the device is off.

**Part A: C3 on USB.** Right after flashing, cable still in.

1. **Record page connects.** On an Android phone with Bluetooth and location
   switched on, open Chrome and go to
   <https://matias-ceau.github.io/power-kettle/record.html>. Tap **Connect**,
   pick **PowerKettle**.
2. **Battery mV is plausible**: within about 50 to 100 mV of your multimeter
   reading at OUT+ to OUT−. Below 3500 mV the LED fast-blinks and the page
   shows "Low battery": charge first (charge port). If a charger is in the
   charge port at the same time, the reading is not meaningful; unplug it.
3. **Start recording** and watch the readouts for 10 to 20 seconds with the
   sensor lying still:
   - **Samples** keeps climbing.
   - **Rate (Hz)** settles at about **400** (anything within about 396 to 404
     is fine; the chip clock is up to about 1 % off by design and the analysis
     corrects for it).
   - **Gaps** stays at 0, **Runs** stays at 1, and **Dropped** stays at 0.
     (A Runs count above 1 means the Bluetooth link dropped and the page
     reconnected; data around each drop is lost.)
   - No "Bluetooth MTU too small" or "Device is not streaming" banner.
4. **Bluetooth packet size (serial log).** Open the serial monitor (see the
   end of this section) and connect the record page again. The log must show
   `[ble] mtu 247 -> 19 samples/packet` shortly after `[ble] connected`. A
   smaller MTU (for example `mtu 23 -> 1 samples/packet`) means the phone did
   not accept a larger packet size: the recording still works but sends far
   more, smaller packets; try another phone or update Chrome.

**Part B: on battery (all USB unplugged).**

5. Unplug the cable. The device keeps running from the battery: the LED
   blinks slowly (or fast, if the battery is below 3500 mV: charge it).
6. Measure C3 **5V** to **GND**: about **4.7 V** (the boost's 5 V minus the
   diode); C3 **3V3** to **GND**: about **3.3 V**.
7. Connect with the record page: LED solid, battery reading close to the
   multimeter at OUT+. Do one short recording (Start, wait 20 s, Stop & save),
   then check the file with `python -m powerkettle info FILE.pkraw` (see
   [recording-protocol.md](recording-protocol.md) for how to get it onto a
   computer). You want 1 run, about 400 Hz, 0 gaps.
8. **Button.** Hold the button for about 1.5 s: the LED goes dark; release.
   The device is off. Press the button once: within a second the LED blinks
   again.
9. **Off current.** Switch the device off with the button. Put the multimeter
   on its **mA** range in series with the red OUT+ wire to the boost (unsolder
   one end, or do this before closing the joint). Write the number down: the
   battery's 520 mAh divided by it is roughly how many hours the device can
   sit switched off. Under 0.5 mA means a month or more. If it reads several
   mA, the boost board idles wastefully (often an always-on LED on it): tell
   me the number.

**Part C: charging.**

10. Plug the charger into the **charge port**: the indicator LED goes dark
    (the device is cut off) and the TP4056's charging LED lights. Unplug: the
    device powers up again and the LED blinks. Hold the button if you want it
    off.

If the sensor is not found, the serial log shows the problem. Open the serial
monitor (`pio device monitor -b 115200` or any serial terminal at **115200
baud** on the C3's USB port). If the BMI160 is not detected it prints the chip
ID failure and retries every second. See troubleshooting.

## 8. Soak test (30 minutes)

A soak test checks that nothing falls over during a long recording. It
catches loose wires, a bad Bluetooth setup, a flaky battery, or a noisy power
supply.

1. Fully charge the LiPo (charge port, until the TP4056's LED shows
   "full"). Unplug. Put the sensor on the desk, **not moving**.
2. The device is on after unplugging (press the button if the LED is dark).
   Put the phone next to it (within 1 m) with the screen on and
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
tens of mV, but this cell is old and this is a first measurement, so your number becomes the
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

Gluing a magnet to the wrong spot is annoying. Test first:

1. Make a dummy: a cardboard box about 50 x 35 x 15 mm, or just use the real
   box lid with nothing in it.
2. Tape it centred on the front face with painter's tape (removes cleanly).
3. Do a few easy swings and snatches with each hand, slowly at first, and
   watch for:
   - the forearm brushing the box;
   - the bell hitting your thighs or hips on the way back;
   - the box touching anything at the top of the snatch.
4. Adjust the position until nothing touches. Mark the final spot with a
   pencil dot.

### Build the box

1. **Rigid sensor board.** Fix the BMI160 board **rigidly** to the box,
   **parallel to the box base** (the side that touches the bell), components
   facing up. Use epoxy or a small screw with spacers. **No foam, no tape
   cushion**: any flex between sensor and bell shows up as noise. The reason
   it must be parallel is that one of the sensor's axes then points straight
   out of the bell's face, which the analysis relies on. It does not matter
   how the box is rotated on the face; the app handles that at the start of
   every session.
2. Put the C3, charger board, boost and battery in the box, with the boost
   at the **far end from the sensor** if you can. Keep wires short and tidy,
   and mount the **push button**, the **indicator LED** and the **charge
   port** in cutouts (small holes you make with a hobby knife or rotary
   tool). Cover bare solder joints, the IRLZ44N's metal tab and the underside
   of the boards with Kapton tape so nothing shorts against anything else
   inside the box. Keep the three 22 Ω resistors away from the cell.
3. The C3's USB-C is only used to flash the firmware (once, plus rare
   updates), so it does not need a cutout: open the box when you need it.
   **Label the charge port "CHARGE (USB-A cable)"** on the outside of the
   box.

### Magnet

1. Roughen the magnet's back and the box base with sandpaper and wipe with
   alcohol.
2. **Epoxy the pot magnet to the box base**, flat side outward (the countersunk
   hole filled by epoxy or left empty, whichever you prefer). Let it cure
   fully (24 h for most epoxies even if the label says 5 minutes).
3. If the raised lettering of the "32KG" plate stops the magnet sitting flat,
   put a **thin rubber pad or a steel washer** between magnet and bell so it
   grips without rocking.
4. Before the first session, pull on the box with your hand sideways and
   upwards: it should not slide. If it slips, add a strip of VHB double-sided
   tape between magnet and bell as a backup.

Check the box after the first few sessions, and tape the cable cutouts if you
see any wobble.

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
| Nothing happens when the button is pressed (USB unplugged), no LED | Battery flat or not connected: check OUT+ to OUT− (0 V on a new board until a charger has been plugged in once). Then follow the chain: OUT+ to GND at the boost input (battery voltage; if 0 V the IRLZ44N is open, see the next row), boost OUT+ (about 5 V), C3 5V (about 4.7 V), C3 3V3 (about 3.3 V). The first place the voltage is missing is the fault. If the voltages are all there, check the button really joins GPIO5 to GND when pressed. |
| Device stays dead with no charger plugged in | The IRLZ44N is not switching on. Its gate (to OUT−) should read the battery voltage with no charger and near 0 V with one. If it reads near 0 V with no charger, the 2N7000's legs are swapped or its gate is missing the 100 kΩ to OUT−. |
| Device keeps running while the charger is plugged in | The 2N7000 is not switching: check the 10 kΩ from the charge port's V to its gate, and the leg order. |
| C3 5V reads well below 4.5 V on battery | Boost not keeping up under load, or a nearly empty battery. |
| C3 not listed in the flash dialog | Charge-only USB cable: use another. Or the device is asleep: press the button. Or hold BOOT while plugging in. |
| LED blinks fast | Low battery: the reading is below 3500 mV. Low battery overrides "solid when connected", so it blinks fast even while connected. Charge the battery (charge port). |
| LED blinks slowly, phone cannot find "PowerKettle" | Bluetooth and location off on the phone; another phone is already connected; or you are not using Chrome. |
| Device switches off by itself | It never does that on purpose. A dark LED without you holding the button means power was lost: a loose wire, an empty battery, or the charger being plugged in. |
| Battery is flat after the device sat "off" for a while | Off is a sleep: see the off current you measured in section 7. Charge it, and tell me the number if it was more than about 1 mA. |
| Record page says no Web Bluetooth | Use Chrome on Android (not Firefox, not an in-app browser). |
| Rate far from 400 Hz, or no samples | Sensor not talking. See next row. |
| Serial log says chip ID failure (retries every second) | BMI160 not found. Check SDA/SCL are not swapped, 3V3 and GND are connected, **SAO is low** (address 0x68), **CS is high**, and no solder bridges. |
| Battery mV reads 0 | Divider not connected to OUT+ or GPIO4, or a broken resistor joint. |
| Battery mV reads about double or half | Check both resistors are really 100 kΩ and the midpoint goes to GPIO4. |
| Charger does nothing | A USB-C to USB-C cable: the 4-pad breakout cannot ask a USB-C charger for power. Use a USB-A to USB-C cable. |
| TP4056's LED flickers while charging | Normal with a low cell (below about 3.6 V): the chip is running into the 22 Ω limit. It steadies as the cell fills. |
| The cell gets warm while charging, or the voltage across the resistor bundle is above 2.2 V | Unplug. Check the charger is in the charge port and not in the TP4056's own socket, and that the bundle measures about 7 Ω. |
| Charging LED never shows "full" | The cell is old and may take a long time to finish. If it has not finished after 6 h, unplug and tell me. |
| Soak test noise well above the expected values | Switching noise from the boost: move it away from the sensor, add a 10 µF capacitor across the BMI160's 3V3 and GND, or check for a loose ground wire. |
| Gaps in a recording | Phone too far, Chrome in the background, battery saver on. |
| Device resets or disconnects when moved | Loose wire or solder joint. Strain-relieve the wires. |
