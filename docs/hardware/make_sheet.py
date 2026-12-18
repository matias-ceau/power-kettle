"""Draws the step pictures of the build sheet into build-sheet.html.

Run:  python docs/hardware/make_sheet.py

The text of the sheet is written by hand in build-sheet.html. This script
only replaces what stands between each pair of markers

    <!--fig:NAME-->  ...  <!--/fig:NAME-->

with a freshly drawn picture. The power-board pictures and the box plans use
the hole map and the part sizes of make_layout.py, and nothing is written
unless that file's checks pass (the hole map gives exactly the circuit of the
wiring table, and no two parts overlap in the box).

Afterwards print build-sheet.html to build-sheet.pdf: A4, no margins,
background graphics on, scale 100 %. From a shell:

    chromium --headless --no-pdf-header-footer \
        --print-to-pdf=docs/hardware/build-sheet.pdf docs/hardware/build-sheet.html
"""
from __future__ import annotations

import pathlib
import re
import sys

sys.path.insert(0, str(pathlib.Path(__file__).parent))
import make_layout as L  # noqa: E402

# Colours follow the legend under the wiring diagram on the sheet.
RED, BLACK, ORANGE, BROWN, PURPLE = "#b3261e", "#222", "#e8590c", "#8a5a00", "#7b3fa0"
PINK, BLUE, GREEN, AMBER, TEAL = "#c2185b", "#1f5fbf", "#1e7a3c", "#b4600a", "#0b7a75"
NET = {
    "GND": BLACK, "BATT": RED, "SW": RED, "5V": ORANGE, "CHG": BROWN, "COLL": BROWN,
    "BASE": PURPLE, "SENSE": PURPLE, "ADC": PURPLE,
}
GHOST = "#c9c5bb"          # wires and parts from earlier steps
PAPER = "#fcfbf7"

# What the builder calls each wire that leaves the power board.
PAD_NAME = {
    "TP4056 OUT-": "OUT−", "TP4056 OUT+": "OUT+", "TP4056 IN+": "IN+",
    "C3 GND": "C3 GND", "C3 GPIO4": "GPIO4", "C3 5V": "C3 5V", "switch output": "switch",
}
# Neighbouring holes that must not be joined: a slip here does harm.
KEEP_APART = [((2, 1), (3, 1)), ((3, 3), (3, 4)), ((4, 5), (4, 6))]


def hole_nets() -> dict:
    """hole -> net, for every hole that a lead, a pad, a bridge or the jumper touches."""
    net = {}
    for p in L.PARTS.values():
        for h, n in p["leads"]:
            net[h] = n
    for h, (n, _) in L.PADS.items():
        net[h] = n
    changed = True
    while changed:
        changed = False
        for a, b in L.BRIDGES + L.JUMPERS:
            for x, y in ((a, b), (b, a)):
                if x in net and y not in net:
                    net[y] = net[x]
                    changed = True
    return net


def check_sheet() -> list[str]:
    errors = []
    net = hole_nets()
    for a, b in KEEP_APART:
        if abs(a[0] - b[0]) + abs(a[1] - b[1]) != 1:
            errors.append(f"keep-apart pair {a}-{b} is not a pair of neighbours")
        if net.get(a) == net.get(b):
            errors.append(f"keep-apart pair {a}-{b} is one net")
        if (a, b) in L.BRIDGES or (b, a) in L.BRIDGES:
            errors.append(f"keep-apart pair {a}-{b} is bridged")
    for a, b in L.BRIDGES:
        if net[a] != net[b]:
            errors.append(f"bridge {a}-{b} joins two nets")
    for _, dest in L.PADS.values():
        if dest not in PAD_NAME:
            errors.append(f"no name for the wire to {dest}")
    return errors


# ------------------------------------------------------------ power board
P = 30.0   # px per hole pitch in the board pictures


def board(stage: str) -> str:
    """One picture of the 7 x 7 board.

    stage: "lying", "standing", "wires" (component side) or "copper"
    (the other side: columns run right to left).
    """
    mirror = stage == "copper"
    wires = stage == "wires"
    left = 104.0 if wires else 36.0
    top = 52.0
    W = left + 6 * P + 36
    H = top + 6 * P + 36
    out = []
    a = out.append

    def hp(c, r):
        return left + ((6 - c) if mirror else c) * P, top + r * P

    a(f'<svg class="pic" xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {W:.0f} {H:.0f}" '
      f'role="img" aria-label="Power board, {stage}">')
    fill = "#f3e6c8" if mirror else "#dce8f7"
    stroke = "#b08a3a" if mirror else BLUE
    a(f'<rect x="{left - P*0.62:.1f}" y="{top - P*0.62:.1f}" width="{P*7.24:.1f}" height="{P*7.24:.1f}" '
      f'rx="5" fill="{fill}" stroke="{stroke}" stroke-width="1.6"/>')
    # column numbers above the board, row numbers on its left; the wires
    # picture needs those two sides for its labels, so there they go below and right
    for c in range(L.COLS):
        x, _ = hp(c, 0)
        y = top + 6 * P + P * 0.62 + 13 if wires else top - P * 0.62 - 6
        a(f'<text class="num" x="{x:.1f}" y="{y:.1f}" text-anchor="middle">{c}</text>')
    for r in range(L.ROWS):
        _, y = hp(0, r)
        xx = left + 6 * P + P * 0.62 + 7 if wires else left - P * 0.62 - 7
        a(f'<text class="num" x="{xx:.1f}" y="{y + 4:.1f}" text-anchor="{"start" if wires else "end"}">{r}</text>')
    if not wires:
        cx = left + 3 * P
        a(f'<text class="num" x="{cx:.1f}" y="{top - P*0.62 - 19:.1f}" text-anchor="middle">column</text>')

    if mirror:
        net = hole_nets()
        for h1, h2 in L.BRIDGES:
            (x1, y1), (x2, y2) = hp(*h1), hp(*h2)
            a(f'<line x1="{x1:.1f}" y1="{y1:.1f}" x2="{x2:.1f}" y2="{y2:.1f}" stroke="{NET[net[h1]]}" '
              'stroke-width="11" stroke-linecap="round"/>')
        for c in range(L.COLS):
            for r in range(L.ROWS):
                x, y = hp(c, r)
                a(f'<circle cx="{x:.1f}" cy="{y:.1f}" r="6.2" fill="#e8c27a" stroke="#b08a3a" stroke-width="1"/>')
                if (c, r) in L.PADS:
                    a(f'<circle cx="{x:.1f}" cy="{y:.1f}" r="4" fill="#fff" stroke="{NET[net[(c, r)]]}" stroke-width="2.4"/>')
                elif (c, r) in net:
                    a(f'<circle cx="{x:.1f}" cy="{y:.1f}" r="3.4" fill="#f4f4f4" stroke="#555" stroke-width="1"/>')
                else:
                    a(f'<circle cx="{x:.1f}" cy="{y:.1f}" r="2.6" fill="#fff"/>')
        for h1, h2 in L.JUMPERS:
            (x1, y1), (x2, y2) = hp(*h1), hp(*h2)
            d = f'M{x1:.1f},{y1:.1f} C{x1 - 46:.1f},{y1 + 62:.1f} {x2 + 70:.1f},{y2 + 34:.1f} {x2:.1f},{y2:.1f}'
            a(f'<path d="{d}" fill="none" stroke="{PAPER}" stroke-width="6.5"/>')
            a(f'<path d="{d}" fill="none" stroke="{BLACK}" stroke-width="3.2" stroke-dasharray="8 4"/>')
            a(f'<circle cx="{x1:.1f}" cy="{y1:.1f}" r="3.6" fill="{BLACK}"/><circle cx="{x2:.1f}" cy="{y2:.1f}" r="3.6" fill="{BLACK}"/>')
        for h1, h2 in KEEP_APART:
            (x1, y1), (x2, y2) = hp(*h1), hp(*h2)
            mx, my = (x1 + x2) / 2, (y1 + y2) / 2
            a(f'<circle cx="{mx:.1f}" cy="{my:.1f}" r="6.4" fill="#fff" stroke="{RED}" stroke-width="1.4"/>')
            a(f'<path d="M{mx-3.2:.1f},{my-3.2:.1f} l6.4,6.4 M{mx+3.2:.1f},{my-3.2:.1f} l-6.4,6.4" '
              f'stroke="{RED}" stroke-width="2.2" stroke-linecap="round"/>')
        a('</svg>')
        return "\n".join(out)

    for c in range(L.COLS):
        for r in range(L.ROWS):
            x, y = hp(c, r)
            a(f'<circle cx="{x:.1f}" cy="{y:.1f}" r="5.2" fill="#fff" stroke="#b08a3a" stroke-width="1.3"/>')

    new_kinds = {"lying": ("lying", "diode"), "standing": ("standing", "to92")}.get(stage, ())
    shown = ("lying", "diode") if stage == "lying" else ("lying", "diode", "standing", "to92")
    # value of each standing resistor: (text, dx, dy from the body's hole, anchor)
    label = {"100k a": ("100k", 0, -12.5, "middle"), "100k b": ("100k", 0, 21.5, "middle"),
             "220": ("220", 0, -12, "middle"), "2k2": ("2.2k", 13, 4, "start")}
    for name, p in L.PARTS.items():
        kind = p["kind"]
        if kind not in shown:
            continue
        new = kind in new_kinds
        pts = [hp(*h) for h, _ in p["leads"]]
        ink = "#222" if new else "#bdb8ac"
        lead = "#777" if new else "#cfcabd"
        if kind in ("lying", "diode"):
            (x1, y1), (x2, y2) = pts[0], pts[-1]
            lo, hi = min(x1, x2), max(x1, x2)
            body = ("#d7b48a" if kind == "lying" else "#333") if new else "#efede7"
            a(f'<line x1="{x1:.1f}" y1="{y1:.1f}" x2="{x2:.1f}" y2="{y2:.1f}" stroke="{lead}" stroke-width="2.2"/>')
            a(f'<rect x="{lo + P*0.55:.1f}" y="{y1 - 8.5:.1f}" width="{hi - lo - P*1.1:.1f}" height="17" rx="7" fill="{body}" stroke="{ink}" stroke-width="1.2"/>')
            if kind == "diode":
                sx = hi - P * 0.55 - 10        # the stripe is at the second lead
                a(f'<rect x="{sx:.1f}" y="{y1 - 8.5:.1f}" width="5.5" height="17" fill="{"#e9e9e9" if new else "#d6d2c8"}"/>')
                if new:
                    a(f'<text class="in w" x="{(lo + hi)/2 - 5:.1f}" y="{y1 + 4:.1f}" text-anchor="middle">{name}</text>')
            elif new:
                a(f'<text class="in" x="{(lo + hi)/2:.1f}" y="{y1 + 4:.1f}" text-anchor="middle">22 Ω</text>')
        elif kind == "to92":
            (x1, y1), _, (x3, _) = pts
            body = "#333" if new else "#efede7"
            a(f'<path d="M{x1 - 12:.1f},{y1 + 7:.1f} L{x3 + 12:.1f},{y1 + 7:.1f} L{x3 + 12:.1f},{y1 - 2:.1f} '
              f'A{(x3 - x1)/2 + 12:.1f},15 0 0 0 {x1 - 12:.1f},{y1 - 2:.1f} Z" fill="{body}" stroke="{ink}" stroke-width="1.2"/>')
            if new:
                for (x, y), lab in zip(pts, "EBC"):
                    a(f'<text class="in w b" x="{x:.1f}" y="{y + 2.5:.1f}" text-anchor="middle">{lab}</text>')
        else:  # standing: body over the first hole, lead bent over to the second
            (x1, y1), (x2, y2) = pts
            a(f'<line x1="{x1:.1f}" y1="{y1:.1f}" x2="{x2:.1f}" y2="{y2:.1f}" stroke="{lead}" stroke-width="2.6"/>')
            a(f'<circle cx="{x1:.1f}" cy="{y1:.1f}" r="10" fill="{"#d7b48a" if new else "#efede7"}" stroke="{ink}" stroke-width="1.2"/>')
            a(f'<circle cx="{x2:.1f}" cy="{y2:.1f}" r="4" fill="{lead}"/>')
            if new:
                s_, dx, dy, anchor = label[name]
                a(f'<text class="in b halo" x="{x1 + dx:.1f}" y="{y1 + dy:.1f}" text-anchor="{anchor}">{s_}</text>')

    if wires:
        # top row: straight up; left side: out to the left, as on the layout drawing
        how = {(0, 0): ("up", 0), (2, 0): ("up", 0), (3, 0): ("up", 13),
               (0, 3): ("left", 0.0), (1, 3): ("left", -0.55), (3, 4): ("left", 0.0), (0, 5): ("left", 0.0)}
        for (c, r), (net, dest) in L.PADS.items():
            x, y = hp(c, r)
            col = NET[net]
            way, shift = how[(c, r)]
            if way == "up":
                ty = top - P * 0.62 - 7 - shift
                a(f'<line x1="{x:.1f}" y1="{y:.1f}" x2="{x:.1f}" y2="{ty + 4:.1f}" stroke="{col}" stroke-width="3.4" stroke-linecap="round"/>')
                a(f'<text class="lab halo" x="{x:.1f}" y="{ty:.1f}" text-anchor="middle" fill="{col}">{PAD_NAME[dest]}</text>')
            else:
                tx = left - P * 1.0
                ty = y + shift * P
                a(f'<path d="M{x:.1f},{y:.1f} L{tx + 5:.1f},{ty:.1f}" fill="none" stroke="{col}" stroke-width="3.4" stroke-linecap="round"/>')
                a(f'<text class="lab" x="{tx:.1f}" y="{ty + 4:.1f}" text-anchor="end" fill="{col}">{PAD_NAME[dest]}</text>')
            a(f'<circle cx="{x:.1f}" cy="{y:.1f}" r="6.6" fill="{col}" stroke="#111" stroke-width="1"/>')
    a('</svg>')
    return "\n".join(out)


# ------------------------------------------------------------ wiring pictures
VB_W, VB_H = 340, 196
MINI_X, MINI_Y, MINI_P = 222.0, 128.0, 9.5        # hole (0, 0) of the small power board


def mini_hp(c, r):
    return MINI_X + c * MINI_P, MINI_Y + r * MINI_P


class Pic:
    def __init__(self, label: str):
        self.out = [f'<svg class="pic" xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {VB_W} {VB_H}" '
                    f'role="img" aria-label="{label}">']

    def a(self, s):
        self.out.append(s)

    def done(self) -> str:
        return "\n".join(self.out + ['</svg>'])

    def wire(self, d, col, new=True, dash=None):
        if not new:
            self.a(f'<path d="{d}" fill="none" stroke="{GHOST}" stroke-width="2.6" stroke-linecap="round"/>')
            return
        extra = f' stroke-dasharray="{dash}"' if dash else ''
        self.a(f'<path d="{d}" fill="none" stroke="{PAPER}" stroke-width="7" stroke-linecap="round"/>')
        self.a(f'<path d="{d}" fill="none" stroke="{col}" stroke-width="3.6" stroke-linecap="round"{extra}/>')

    def pad(self, x, y, text="", dx=0.0, dy=0.0, anchor="start", hot=True):
        if hot:
            self.a(f'<circle cx="{x}" cy="{y}" r="4.8" fill="#e8c27a" stroke="#7a5a12" stroke-width="1.2"/>')
        else:
            self.a(f'<circle cx="{x}" cy="{y}" r="3.4" fill="#f3f1ea" stroke="{GHOST}" stroke-width="1"/>')
        if text:
            cls = "pin" if hot else "pin g"
            self.a(f'<text class="{cls}" x="{x + dx}" y="{y + dy}" text-anchor="{anchor}">{text}</text>')

    def box(self, x, y, w, h, cls="mod", rx=5):
        self.a(f'<rect class="{cls}" x="{x}" y="{y}" width="{w}" height="{h}" rx="{rx}"/>')

    def text(self, x, y, s, cls="sub", anchor="middle"):
        self.a(f'<text class="{cls}" x="{x}" y="{y}" text-anchor="{anchor}">{s}</text>')

    # ---- the parts, always drawn the same way and in the same place
    def miniboard(self, hot=(), ghost=False):
        x0, y0 = MINI_X - 8, MINI_Y - 8
        side = 6 * MINI_P + 16
        self.a(f'<rect x="{x0}" y="{y0}" width="{side}" height="{side}" rx="3" '
               f'fill="{"#f1f4f9" if ghost else "#dce8f7"}" stroke="{GHOST if ghost else BLUE}" stroke-width="1.4"/>')
        for c in range(L.COLS):
            for r in range(L.ROWS):
                x, y = mini_hp(c, r)
                self.a(f'<circle cx="{x}" cy="{y}" r="1.6" fill="#fff" stroke="{"#d8d3c6" if ghost else "#b08a3a"}" stroke-width="0.7"/>')
        for h, (net, _) in L.PADS.items():
            x, y = mini_hp(*h)
            if h in hot:
                self.a(f'<circle cx="{x}" cy="{y}" r="4" fill="{NET[net]}" stroke="#111" stroke-width="0.9"/>')
            else:
                self.a(f'<circle cx="{x}" cy="{y}" r="2.8" fill="{GHOST}"/>')
        cls = "ttl g" if ghost else "ttl"
        self.text(MINI_X + 6 * MINI_P + 14, MINI_Y + 24, "power", cls, "start")
        self.text(MINI_X + 6 * MINI_P + 14, MINI_Y + 38, "board", cls, "start")

    TP = dict(bp=(124, 44), bm=(124, 76), outm=(176, 88), outp=(222, 88), inp=(268, 88))

    def tp4056(self, hot=("bp", "bm", "outm", "outp", "inp"), ghost=False):
        self.box(112, 12, 180, 88, "mod g" if ghost else "mod")
        self.text(206, 36, "TP4056", "ttl g" if ghost else "ttl")
        t = self.TP
        self.pad(*t["bp"], "B+", 9, 4, hot="bp" in hot)
        self.pad(*t["bm"], "B−", 9, 4, hot="bm" in hot)
        self.pad(*t["outm"], "OUT−", 0, -10, "middle", hot="outm" in hot)
        self.pad(*t["outp"], "OUT+", 0, -10, "middle", hot="outp" in hot)
        self.pad(*t["inp"], "IN+", 0, -10, "middle", hot="inp" in hot)

    def board_wires(self, new=True):
        t = self.TP
        for key, hole, col in (("outm", (0, 0), BLACK), ("outp", (2, 0), RED), ("inp", (3, 0), BROWN)):
            (x1, y1), (x2, y2) = t[key], mini_hp(*hole)
            self.wire(f'M{x1},{y1} C{x1},{y1 + 22} {x2},{y2 - 22} {x2},{y2}', col, new)

    C3_TOP = ["5V", "G", "3V3", "4", "3", "2", "1", "0"]
    C3_BOT = ["5", "6", "7", "8", "9", "10", "20", "21"]

    def c3(self, y, hot=()):
        """ESP32-C3 SuperMini, USB socket to the left, parts up. Returns pin -> (x, y)."""
        x = 14
        self.box(x, y, 190, 82, "mod")
        self.a(f'<rect x="{x - 13}" y="{y + 23}" width="27" height="36" rx="4" fill="#6b7280" stroke="#222" stroke-width="1.2"/>')
        self.text(x + 0.5, y + 45, "USB", "in w b")
        self.text(x + 92, y + 46, "ESP32-C3", "ttl")
        self.a(f'<path d="M{x + 180},{y + 28} v26 M{x + 185},{y + 28} v26" stroke="{RED}" stroke-width="1.4" stroke-dasharray="3 2.5" fill="none"/>')
        self.text(x + 175, y + 45, "antenna", "tiny", "end")
        pins = {}
        for i, (t, b) in enumerate(zip(self.C3_TOP, self.C3_BOT)):
            px = x + 26 + 20 * i
            pins[t] = (px, y + 9)
            pins[b] = (px, y + 73)
            self.pad(px, y + 9, t, 0, 16, "middle", hot=t in hot)
            self.pad(px, y + 73, b, 0, -9, "middle", hot=b in hot)
        return pins


def harness(step: str) -> str:
    if step == "charger":
        p = Pic("TP4056 to the power board, then the battery")
        p.box(6, 26, 64, 70, "bat")
        p.text(34, 58, "LiPo", "ttl")
        p.text(34, 72, "602535", "sub")
        p.tp4056()
        p.miniboard(hot=((0, 0), (2, 0), (3, 0)))
        x, y = p.TP["outp"]
        p.wire(f'M{x},{y} C{x - 4},{y + 46} 176,152 132,152', RED)          # left free for the switch
        p.a('<rect x="114" y="146" width="18" height="12" rx="2" fill="#f2c94c" stroke="#8a5a00" stroke-width="1"/>')
        p.text(108, 150, "for the switch:", "note", "end")
        p.text(108, 163, "tape the end", "note", "end")
        p.board_wires()
        p.wire('M70,46 C92,46 100,44 124,44', RED)
        p.wire('M70,78 C92,78 100,76 124,76', TEAL)
        p.text(62, 50, "+", "pin", "end")
        p.text(62, 82, "−", "pin", "end")
        p.tp4056()                                    # pads on top of the wire ends
        p.text(6, 114, "Battery last:", "note b", "start")
        p.text(6, 127, "red, then black", "note", "start")
        return p.done()

    if step == "switch":
        p = Pic("Switch and battery gauge")
        p.tp4056(hot=("outp", "outm"), ghost=True)
        p.miniboard(hot=((0, 5),), ghost=True)
        p.board_wires(new=False)
        p.box(6, 6, 92, 52, "mod")                                         # gauge
        for i in range(4):
            p.a(f'<rect x="{23 + 15 * i}" y="12" width="10" height="10" rx="2" fill="#3fb37f" stroke="#222" stroke-width="0.8"/>')
        p.text(52, 37, "gauge", "ttl")
        p.a('<path d="M62,100 L76,80" stroke="#8a8f98" stroke-width="7" stroke-linecap="round"/>')   # lever
        p.box(6, 98, 86, 72, "mod")
        for yy in (128, 144, 160):
            p.a(f'<rect x="92" y="{yy - 4}" width="12" height="8" fill="#c8ccd3" stroke="#222" stroke-width="1"/>')
        p.text(12, 114, "toggle switch", "pin", "start")
        p.text(87, 132, "not used", "pin g", "end")
        p.text(87, 148, "middle pin", "pin", "end")
        p.text(87, 164, "outer pin", "pin", "end")
        ox, oy = p.TP["outp"]
        mx, my = p.TP["outm"]
        sx, sy = mini_hp(0, 5)
        p.wire(f'M86,46 C108,46 104,114 142,114 C164,114 {mx},108 {mx},{my}', BLACK)      # gauge - to OUT-
        p.wire(f'M{ox},{oy} C{ox - 2},132 160,144 104,144', RED)                            # OUT+ to the middle pin
        p.wire(f'M104,160 C140,160 180,{sy} {sx},{sy}', RED)                                # outer pin to the board
        p.wire('M16,46 C-9,70 -7,192 52,192 C110,192 134,182 104,160', RED)                 # gauge + to the outer pin
        p.pad(16, 46, "+", 9, 4)
        p.pad(86, 46, "−", -9, 4, "end")
        p.tp4056(hot=("outp", "outm"), ghost=True)
        p.a(f'<circle cx="{sx}" cy="{sy}" r="4" fill="{RED}" stroke="#111" stroke-width="0.9"/>')
        return p.done()

    if step == "c3":
        p = Pic("Power board to the ESP32-C3")
        y0 = 106
        p.miniboard(hot=((0, 3), (1, 3), (3, 4)))
        pins = p.c3(y0)
        for hole, pin, col, cy in (((3, 4), "5V", ORANGE, -26), ((0, 3), "G", BLACK, 6), ((1, 3), "4", PURPLE, 40)):
            (x1, y1), (x2, y2) = mini_hp(*hole), pins[pin]
            p.wire(f'M{x1},{y1} C{x1},{cy} {x2},{cy} {x2},{y2}', col)
        p.miniboard(hot=((0, 3), (1, 3), (3, 4)))
        p.c3(y0, hot=("5V", "G", "4"))
        p.text(334, 16, "C3 seen with", "note", "end")
        p.text(334, 29, "its parts up,", "note", "end")
        p.text(334, 42, "USB on the left", "note", "end")
        return p.done()

    if step == "sensor":
        p = Pic("ESP32-C3 to the BMI160")
        y0 = 64
        pins = p.c3(y0)
        p.box(262, 6, 72, 184, "sens")
        names = ["SAO", "GND", "3V3", "CS", "INT1", "SCL", "SDA"]
        bm = {n: (273, 22 + 23.5 * i) for i, n in enumerate(names)}
        g, v, i3, s7, s6 = pins["G"], pins["3V3"], pins["3"], pins["7"], pins["6"]
        yg, yv, yi, yc, yd = (bm[n][1] for n in ("GND", "3V3", "INT1", "SCL", "SDA"))
        p.wire(f'M{g[0]},{g[1]} C{g[0]},8 170,{yg} 273,{yg}', BLACK)
        p.wire(f'M{v[0]},{v[1]} C{v[0]},30 190,{yv} 273,{yv}', PINK)
        p.wire(f'M{i3[0]},{i3[1]} C{i3[0]},52 204,54 218,84 C228,104 246,{yi} 273,{yi}', AMBER)
        p.wire(f'M{s7[0]},{s7[1]} C{s7[0]},172 200,176 218,160 C230,150 246,{yc} 273,{yc}', GREEN)
        p.wire(f'M{s6[0]},{s6[1]} C{s6[0]},200 216,200 238,184 C248,176 254,{yd} 273,{yd}', BLUE)
        p.wire(f'M273,{bm["SAO"][1]} C250,{bm["SAO"][1]} 250,{yg} 273,{yg}', BLACK, dash="5 3.5")
        p.wire(f'M273,{yv} C250,{yv} 250,{bm["CS"][1]} 273,{bm["CS"][1]}', PINK, dash="5 3.5")
        p.c3(y0, hot=("G", "3V3", "3", "6", "7"))
        for n, (x, y) in bm.items():
            p.pad(x, y, n, 10, 4)
        p.text(300, 184, "BMI160", "ttl")
        p.text(6, 13, "dashed: only if that pin was open (step 1)", "note", "start")
        return p.done()
    raise ValueError(step)


# ------------------------------------------------------------ box, actual size
def item(name):
    return [it for it in L.ITEMS if it[0] == name]


def box_plan(layer: str) -> str:
    """Top view of the box at actual size: 1 unit = 1 mm. layer: "floor" or "upper"."""
    Wmm, Hmm = (56.0, 55.0) if layer == "floor" else (62.0, 55.0)
    out = []
    a = out.append
    a(f'<svg class="mm" xmlns="http://www.w3.org/2000/svg" viewBox="-2 -2 {Wmm} {Hmm}" '
      f'width="{Wmm}mm" height="{Hmm}mm" role="img" aria-label="Box, {layer} layer, actual size">')
    a('<rect x="0" y="0" width="50" height="50" rx="3" fill="#d9d4c7" stroke="#222" stroke-width="0.25"/>')
    w = L.WALL
    a(f'<rect x="{w}" y="{w}" width="{L.IN_W}" height="{L.IN_H}" rx="2" fill="#f4f2ec"/>')
    for k in range(1, 10):
        a(f'<path d="M{w + 5*k},{w} v{L.IN_H} M{w},{w + 5*k} h{L.IN_W}" stroke="#dcd8cc" stroke-width="0.12"/>')

    def rect(x, y, ww, hh, cls, rx=0.5):
        a(f'<rect class="{cls}" x="{w + x}" y="{w + y}" width="{ww}" height="{hh}" rx="{rx}"/>')

    def text(x, y, s, cls="t", anchor="middle"):
        a(f'<text class="{cls}" x="{w + x}" y="{w + y}" text-anchor="{anchor}">{s}</text>')

    ghost = layer != "floor"
    for name, x, y, ww, hh, lay, *_ in L.ITEMS:
        if lay != "floor":
            continue
        cls = {"LiPo 602535": "bat", "BMI160": "sens", "Spacer": "sp", "Power board": "pb"}[name]
        rect(x, y, ww, hh, "gh" if ghost else cls)
    if not ghost:
        text(18.5, 13, "LiPo 602535", "t b")
        text(18.5, 15.6, "flat on the plate", "t")
        text(12, 36.4, "BMI160", "t b")
        text(12, 38.9, "in epoxy", "t")
        text(2.0, 27.9, "spacer", "t s", "start")
        text(21.5, 27.9, "spacer", "t s", "middle")
        ox, oy = L.BOARD_ORIGIN
        for c in range(L.COLS):
            for r in range(L.ROWS):
                a(f'<circle cx="{w + ox + c*L.PITCH:.2f}" cy="{w + oy + r*L.PITCH:.2f}" r="0.42" fill="#fff" stroke="#b08a3a" stroke-width="0.12"/>')
        for (c, r), (net, _) in L.PADS.items():
            a(f'<circle cx="{w + ox + c*L.PITCH:.2f}" cy="{w + oy + r*L.PITCH:.2f}" r="0.7" fill="{NET[net]}"/>')
        text(37.5, 27.9, "power board", "t s", "middle")
        a(f'<path d="M{w + 27.3},{w + 29.8} v15.4" stroke="{BLUE}" stroke-width="0.2"/>')
        a(f'<text class="t s" transform="translate({w + 26.6},{w + 37.5}) rotate(-90)" text-anchor="middle">column 0</text>')
    else:
        (_, x, y, ww, hh, *_), = item("TP4056")
        rect(x, y, ww, hh, "up")
        a(f'<rect x="{w + 1.2}" y="{w + 7.5}" width="3.6" height="6" fill="#6b7280"/>')
        text(19, 8.6, "TP4056", "t b")
        text(19, 11.1, "taped on the battery", "t")
        text(6.2, 16.6, "◄ IN+ end", "t s", "start")
        text(32, 16.6, "B, OUT end ►", "t s", "end")
        (_, x, y, ww, hh, *_), = item("LED gauge")
        rect(x, y, ww, hh, "up")
        text(18, 23.2, "gauge", "t")
        (_, x, y, ww, hh, *_), = item("Toggle switch")
        rect(x, y, ww, hh, "sw")
        a(f'<rect x="{w + 47}" y="{w + 10.2}" width="{w + 6.5}" height="3.6" rx="0.6" fill="#8a8f98" stroke="#222" stroke-width="0.2"/>')
        text(42, 11.6, "toggle", "t")
        text(42, 14.0, "switch", "t")
        (_, x, y, ww, hh, *_), = item("ESP32-C3")
        rect(x, y, ww, hh, "up")
        a(f'<rect x="{w - 0.8}" y="{w + 33.5}" width="7.5" height="7" rx="0.6" fill="#6b7280"/>')
        text(3.0, 37.8, "USB", "t w s")
        text(0.9, 31.4, "ESP32-C3", "t b", "start")
        text(0.9, 44.4, "on the spacers", "t", "start")
        a(f'<rect x="{w + 17.5}" y="{w + 28.5}" width="9.5" height="17" fill="none" stroke="{RED}" stroke-width="0.25" stroke-dasharray="0.9 0.6"/>')
        a(f'<text class="t s" fill="{RED}" transform="translate({w + 24.6},{w + 37}) rotate(-90)" text-anchor="middle">antenna: keep clear</text>')
    a('</svg>')
    return "\n".join(out)


def box_side() -> str:
    """Section through the lower half of the box, on the bell, at actual size."""
    out = []
    a = out.append
    Wmm, Hmm = 72.0, 24.5
    base = 15.5      # y of the top of the steel plate's underside (inside floor level)
    a(f'<svg class="mm" xmlns="http://www.w3.org/2000/svg" viewBox="-2 0 {Wmm} {Hmm}" '
      f'width="{Wmm}mm" height="{Hmm}mm" role="img" aria-label="Side view of the box on the bell, actual size">')
    w = L.WALL

    def zr(x, ww, z0, z1, cls, rx=0.3):
        a(f'<rect class="{cls}" x="{w + x:.2f}" y="{base - z1:.2f}" width="{ww}" height="{z1 - z0:.2f}" rx="{rx}"/>')

    # bell, epoxy and magnets under the floor
    a(f'<rect x="-1" y="{base + 4}" width="52" height="4" fill="#2a2f3a"/>')
    a(f'<rect x="0" y="{base + 1}" width="50" height="3" fill="#f6c9a6"/>')
    for mx in (5, 20, 35):
        a(f'<rect x="{mx}" y="{base}" width="10" height="4" fill="#7a8290" stroke="#222" stroke-width="0.2"/>')
    # walls, floor, lid
    a(f'<path d="M0,{base + 1} V{base - 13.6} M50,{base + 1} V{base - 13.6}" stroke="#222" stroke-width="0.5" fill="none"/>')
    for x0, x1 in ((0, 5), (15, 20), (30, 35), (45, 50)):
        a(f'<rect x="{x0}" y="{base}" width="{x1 - x0}" height="1" fill="#d9d4c7"/>')
    a(f'<path d="M-0.6,{base - 13.3} H50.6" stroke="{TEAL}" stroke-width="0.5" stroke-dasharray="1.6 0.8"/>')
    zr(0, L.IN_W, 0, 1.0, "plate", 0)
    zr(0.5, 3, 1.0, 5.5, "sp")
    zr(20.5, 2, 1.0, 5.5, "sp")
    zr(4, 16, 1.0, 3.0, "sens")
    zr(0, 22.5, 5.5, 6.5, "up")
    zr(-0.8, 7.5, 6.5, 9.7, "usb")
    zr(9, 4, 6.5, 7.8, "chip")
    zr(28.5, 18, 1.0, 2.6, "pb")
    for cx in (31, 34.5, 38):
        zr(cx, 2.5, 2.6, 5.4, "chip")
    zr(40.5, 2.6, 2.6, 11.2, "chip")
    zr(43.5, 2.6, 2.6, 11.2, "chip")
    labels = [
        (base - 13.3, "clear lid"),
        (base - 8.0, "C3 on spacers"),
        (base - 2.0, "BMI160 in epoxy"),
        (base - 0.5, "steel plate"),
        (base + 2.6, "magnets + epoxy"),
        (base + 6.0, "kettlebell"),
    ]
    ys = [1.9, 5.6, 9.3, 13.0, 16.7, 20.4]
    for (y, s), ty in zip(labels, ys):
        ty += 1.4
        a(f'<path d="M50.8,{y:.2f} L53.6,{ty - 0.6:.2f}" stroke="#5b6472" stroke-width="0.15" fill="none"/>')
        a(f'<text class="t" x="54.1" y="{ty:.2f}">{s}</text>')
    a('</svg>')
    return "\n".join(out)


FIGURES = {
    "board-lying": lambda: board("lying"),
    "board-standing": lambda: board("standing"),
    "board-wires": lambda: board("wires"),
    "board-copper": lambda: board("copper"),
    "wire-charger": lambda: harness("charger"),
    "wire-switch": lambda: harness("switch"),
    "wire-c3": lambda: harness("c3"),
    "wire-sensor": lambda: harness("sensor"),
    "box-floor": lambda: box_plan("floor"),
    "box-upper": lambda: box_plan("upper"),
    "box-side": box_side,
}


def main() -> int:
    errors = L.check_board() + L.check_box() + check_sheet()
    for e in errors:
        print("ERROR:", e)
    if errors:
        return 1
    path = pathlib.Path(__file__).with_name("build-sheet.html")
    html = path.read_text(encoding="utf-8")
    for name, draw in FIGURES.items():
        pattern = re.compile(rf"(<!--fig:{name}-->).*?(<!--/fig:{name}-->)", re.S)
        if len(pattern.findall(html)) != 1:
            print(f"ERROR: build-sheet.html needs exactly one pair of markers for {name}")
            return 1
        html = pattern.sub(lambda m, d=draw: m.group(1) + "\n" + d() + "\n" + m.group(2), html)
    path.write_text(html, encoding="utf-8")
    print(f"nets OK, no overlaps; drew {len(FIGURES)} pictures into", path)
    return 0


if __name__ == "__main__":
    sys.exit(main())
