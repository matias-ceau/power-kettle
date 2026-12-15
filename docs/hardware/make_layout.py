"""Draws docs/hardware/layout.svg: where each part sits in the 50 x 50 x 15 mm box.

Run:  python docs/hardware/make_layout.py

Before writing the picture it checks that the perfboard hole map below
produces exactly the circuit of the wiring table in build-guide.md section 3
(every net, nothing extra), and that no two parts overlap in the box.
"""
from __future__ import annotations

import itertools
import pathlib
import sys

# ---------------------------------------------------------------- perfboard
# Small "power board": 7 columns x 7 rows of a 2.54 mm perfboard.
# (c, r): c = column 0..6 left to right, r = row 0..6 top to bottom, seen
# from the component side, with row 0 facing the battery and column 0
# facing the C3.

PITCH = 2.54
COLS, ROWS = 7, 7

# Part leads: name -> list of (hole, net). "lying" parts have their body over
# the holes between the two leads; "standing" parts take only their two holes.
PARTS = {
    "R22 a":  dict(kind="lying",    leads=[((3, 1), "CHG"), ((6, 1), "COLL")]),
    "R22 b":  dict(kind="lying",    leads=[((3, 2), "CHG"), ((6, 2), "COLL")]),
    "R22 c":  dict(kind="lying",    leads=[((3, 3), "CHG"), ((6, 3), "COLL")]),
    "Q S8550": dict(kind="to92",    leads=[((4, 4), "5V"), ((5, 4), "BASE"), ((6, 4), "COLL")]),
    "D1":     dict(kind="diode",    leads=[((1, 5), "SW"), ((4, 5), "5V")]),      # stripe at (4,5)
    "D2":     dict(kind="diode",    leads=[((1, 6), "SW"), ((4, 6), "SENSE")]),   # stripe at (4,6)
    "220":    dict(kind="standing", leads=[((5, 5), "BASE"), ((5, 6), "SENSE")]),
    "2k2":    dict(kind="standing", leads=[((6, 6), "SENSE"), ((6, 5), "GND")]),
    "100k a": dict(kind="standing", leads=[((2, 1), "BATT"), ((1, 1), "ADC")]),
    "100k b": dict(kind="standing", leads=[((1, 2), "ADC"), ((0, 2), "GND")]),
}

# Wire pads: hole -> (net, where the wire goes)
PADS = {
    (0, 0): ("GND", "TP4056 OUT-"),
    (2, 0): ("BATT", "TP4056 OUT+"),
    (3, 0): ("CHG", "TP4056 IN+"),
    (0, 3): ("GND", "C3 GND"),
    (1, 3): ("ADC", "C3 GPIO4"),
    (3, 4): ("5V", "C3 5V"),
    (0, 5): ("SW", "switch output"),
}

# Solder bridges between neighbouring holes on the copper side.
BRIDGES = [
    ((0, 0), (0, 1)), ((0, 1), (0, 2)), ((0, 2), (0, 3)),          # GND
    ((1, 1), (1, 2)), ((1, 2), (1, 3)),                            # ADC
    ((2, 0), (2, 1)),                                              # BATT
    ((3, 0), (3, 1)), ((3, 1), (3, 2)), ((3, 2), (3, 3)),          # CHG
    ((6, 1), (6, 2)), ((6, 2), (6, 3)), ((6, 3), (6, 4)),          # COLL
    ((3, 4), (4, 4)), ((4, 4), (4, 5)),                            # 5V
    ((0, 5), (1, 5)), ((1, 5), (1, 6)),                            # SW
    ((5, 4), (5, 5)),                                              # BASE
    ((4, 6), (5, 6)), ((5, 6), (6, 6)),                            # SENSE
]
# Insulated jumpers on the copper side (not neighbours).
JUMPERS = [((0, 1), (6, 5))]                                       # GND

# The circuit from the wiring table, as net -> set of endpoints.
EXPECTED = {
    "GND":   {"TP4056 OUT-", "C3 GND", "2k2", "100k b"},
    "BATT":  {"TP4056 OUT+", "100k a"},
    "ADC":   {"100k a", "100k b", "C3 GPIO4"},
    "CHG":   {"TP4056 IN+", "R22 a", "R22 b", "R22 c"},
    "COLL":  {"R22 a", "R22 b", "R22 c", "Q S8550"},
    "5V":    {"C3 5V", "Q S8550", "D1"},
    "BASE":  {"Q S8550", "220"},
    "SW":    {"switch output", "D1", "D2"},
    "SENSE": {"D2", "220", "2k2"},
}


def lying_body(leads):
    (c0, r0), (c1, r1) = leads[0][0], leads[-1][0]
    assert r0 == r1, "lying parts run along a row"
    lo, hi = sorted((c0, c1))
    return [(c, r0) for c in range(lo + 1, hi)]


def check_board() -> list[str]:
    errors = []
    holes = list(itertools.product(range(COLS), range(ROWS)))
    use = {}  # hole -> what sits in it from the component side

    def claim(h, what):
        if h not in holes:
            errors.append(f"{what}: hole {h} is off the board")
        elif h in use:
            errors.append(f"hole {h}: {what} and {use[h]}")
        else:
            use[h] = what

    for name, p in PARTS.items():
        for h, _ in p["leads"]:
            claim(h, name)
        if p["kind"] in ("lying", "diode"):
            for h in lying_body(p["leads"]):
                claim(h, f"{name} body")
    for h, (_, dest) in PADS.items():
        claim(h, f"wire to {dest}")

    # union-find over holes
    parent = {h: h for h in holes}

    def find(h):
        while parent[h] != h:
            parent[h] = parent[parent[h]]
            h = parent[h]
        return h

    for a, b in BRIDGES:
        if abs(a[0] - b[0]) + abs(a[1] - b[1]) != 1:
            errors.append(f"bridge {a}-{b} is not between neighbours")
        parent[find(a)] = find(b)
    for a, b in JUMPERS:
        parent[find(a)] = find(b)

    # every hole that carries a net must agree with its group
    groups: dict = {}
    for name, p in PARTS.items():
        for h, net in p["leads"]:
            groups.setdefault(find(h), {}).setdefault(net, set()).add(name)
    for h, (net, dest) in PADS.items():
        groups.setdefault(find(h), {}).setdefault(net, set()).add(dest)

    got = {}
    for g, nets in groups.items():
        if len(nets) > 1:
            errors.append(f"short: nets {sorted(nets)} are joined")
        for net, ends in nets.items():
            if net in got:
                errors.append(f"net {net} is split in two pieces")
            got[net] = ends
    for net, ends in EXPECTED.items():
        if got.get(net) != ends:
            errors.append(f"net {net}: expected {sorted(ends)}, got {sorted(got.get(net, []))}")
    for net in got:
        if net not in EXPECTED:
            errors.append(f"unexpected net {net}")
    return errors


# ---------------------------------------------------------------- box plan
# Interior of a 50 x 50 x 15 mm box with 1.5 mm walls: 47 x 47 mm, 13 mm high.
# x to the right, y down, origin at the inside top-left corner. mm.
IN_W = IN_H = 47.0
WALL = 1.5

# (name, x, y, w, h, layer, z_bottom, z_top)
ITEMS = [
    ("LiPo 602535",       1.0,  1.0, 35.0, 25.0, "floor", 1.0, 7.0),
    ("TP4056",            5.0,  2.0, 28.0, 17.0, "top",   7.5, 11.8),
    ("LED gauge",        12.0, 19.5, 12.0,  6.0, "top",   7.5,  9.5),
    ("Toggle switch",    37.0,  5.6, 10.0, 12.8, "side",  4.5, 12.5),
    ("BMI160",            4.0, 30.5, 16.0, 13.0, "floor", 1.0,  3.0),
    ("ESP32-C3",          0.0, 28.0, 22.5, 18.0, "top",   5.5,  9.7),
    ("Spacer",            0.5, 29.0,  3.0, 16.0, "floor", 1.0,  5.5),
    ("Spacer",           20.5, 29.0,  2.0, 16.0, "floor", 1.0,  5.5),
    ("Power board",      28.5, 28.5, 18.0, 18.0, "floor", 1.0, 11.5),
]
BOARD_ORIGIN = (28.5 + 1.27, 28.5 + 1.27)   # centre of hole (0, 0)


def check_box() -> list[str]:
    errors = []
    for n, x, y, w, h, *_ , zt in ITEMS:
        if x < 0 or y < 0 or x + w > IN_W + 0.01 or y + h > IN_H + 0.01:
            errors.append(f"{n} sticks out of the box")
        if zt > 13.0:
            errors.append(f"{n} is {zt} mm high, lid is at 13")
    for a, b in itertools.combinations(ITEMS, 2):
        ax, ay, aw, ah, az0, az1 = a[1], a[2], a[3], a[4], a[6], a[7]
        bx, by, bw, bh, bz0, bz1 = b[1], b[2], b[3], b[4], b[6], b[7]
        if ax < bx + bw and bx < ax + aw and ay < by + bh and by < ay + ah \
                and az0 < bz1 and bz0 < az1:
            errors.append(f"{a[0]} and {b[0]} overlap")
    return errors


# ---------------------------------------------------------------- drawing
NET_COLOUR = {
    "GND": "#222", "BATT": "#b3261e", "SW": "#b3261e", "5V": "#d9480f",
    "CHG": "#7b3fa0", "COLL": "#7b3fa0", "BASE": "#0b7a75", "SENSE": "#0b7a75",
    "ADC": "#1f5fbf",
}


def svg() -> str:
    out = []
    a = out.append
    W, H = 1180, 1010
    a(f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {W} {H}" width="{W}" height="{H}" '
      'role="img" aria-labelledby="t d" font-family="Helvetica, Arial, sans-serif">')
    a('<title id="t">Power Kettle box layout</title>')
    a('<desc id="d">To-scale top view of the 50 by 50 by 15 mm box: battery with the TP4056 '
      'riding on it across the top half, toggle switch through the right wall, ESP32-C3 at the '
      'bottom left with its USB-C at the left wall, raised on spacers over the BMI160 which is '
      'glued to the steel floor, and a 7 by 7 hole perfboard power board at the bottom right '
      'carrying the diodes, transistor and resistors. A side view shows the heights. A hole map '
      'of the power board shows each part, the solder bridges and the one insulated jumper.</desc>')
    a('''<style>
  .bg { fill: #fbfaf6; stroke: #333; stroke-width: 1; }
  .wall { fill: #d9d4c7; stroke: #222; stroke-width: 1.5; }
  .inside { fill: #f4f2ec; stroke: none; }
  .floor { fill: #e9edf3; stroke: #222; stroke-width: 1.5; }
  .top { fill: #e6f2e6; stroke: #222; stroke-width: 1.5; fill-opacity: 0.85; }
  .bmi { fill: #e7dcf3; stroke: #4b2a7a; stroke-width: 1.5; }
  .bat { fill: #fff1c2; stroke: #8a5a00; stroke-width: 1.5; }
  .pb { fill: #dce8f7; stroke: #1f5fbf; stroke-width: 1.5; }
  .sp { fill: #cfcfcf; stroke: #555; stroke-width: 1; }
  .ant { fill: none; stroke: #a1261c; stroke-width: 1.5; stroke-dasharray: 4 3; }
  .ttl { font-size: 17px; font-weight: bold; fill: #111; }
  .lbl { font-size: 13px; fill: #111; }
  .b { font-weight: bold; }
  .sub { font-size: 12px; fill: #333; }
  .note { font-size: 13px; fill: #111; }
  .hole { fill: #fff; stroke: #b08a3a; stroke-width: 1.5; }
  .copper { fill: #e8c27a; stroke: none; }
</style>''')
    a(f'<rect class="bg" x="0.5" y="0.5" width="{W-1}" height="{H-1}" rx="6"/>')

    # ---- top view, 8 px per mm
    S = 8.0
    ox, oy = 40, 70
    a(f'<text class="ttl" x="{ox}" y="40">1. Top view, to scale (lid off). Grid = 5 mm.</text>')
    a(f'<text class="sub" x="{ox}" y="58">Print at 100 %: the box outline is then 50 mm wide; measure it to check.</text>')
    bx, by = ox, oy
    a(f'<rect class="wall" x="{bx}" y="{by}" width="{50*S}" height="{50*S}" rx="{3*S}"/>')
    ix, iy = bx + WALL * S, by + WALL * S
    a(f'<rect class="inside" x="{ix}" y="{iy}" width="{IN_W*S}" height="{IN_H*S}" rx="{2*S}"/>')
    for k in range(1, 10):
        a(f'<line x1="{ix + k*5*S}" y1="{iy}" x2="{ix + k*5*S}" y2="{iy + IN_H*S}" stroke="#ddd" stroke-width="0.7"/>')
        a(f'<line x1="{ix}" y1="{iy + k*5*S}" x2="{ix + IN_W*S}" y2="{iy + k*5*S}" stroke="#ddd" stroke-width="0.7"/>')

    def rect(x, y, w, h, cls, rx=2):
        a(f'<rect class="{cls}" x="{ix + x*S:.1f}" y="{iy + y*S:.1f}" width="{w*S:.1f}" height="{h*S:.1f}" rx="{rx}"/>')

    def text(x, y, s, cls="lbl", anchor="middle"):
        a(f'<text class="{cls}" x="{ix + x*S:.1f}" y="{iy + y*S:.1f}" text-anchor="{anchor}">{s}</text>')

    # floor layer
    rect(1, 1, 35, 25, "bat")
    text(30, 22.2, "LiPo 602535", "sub")
    text(30, 24.2, "(floor, 6 mm)", "sub")
    rect(4, 30.5, 16, 13, "bmi")
    rect(0.5, 29, 3, 16, "sp")
    rect(20.5, 29, 2, 16, "sp")
    rect(28.5, 28.5, 18, 18, "pb")
    # top layer
    rect(5, 2, 28, 17, "top")
    text(19, 9, "TP4056", "lbl b")
    text(19, 11.4, "glued on top of the battery", "sub")
    text(19, 13.6, "IN+ end  ◄        ► B / OUT end", "sub")
    a(f'<rect x="{ix + 1.2*S}" y="{iy + 7.5*S}" width="{3.6*S}" height="{6*S}" fill="#555"/>')
    text(3.0, 17.8, "USB", "sub")
    text(3.0, 19.4, "taped", "sub")
    rect(12, 19.5, 12, 6, "top")
    text(18, 23.2, "LED gauge", "sub")
    rect(37, 5.6, 10, 12.8, "floor")
    text(42, 11.2, "toggle", "sub")
    text(42, 12.9, "switch", "sub")
    a(f'<rect x="{ix + 47*S}" y="{iy + 10.2*S}" width="{1.5*S + 14}" height="{3.6*S}" fill="#888" stroke="#222"/>')
    text(50.5, 9.4, "lever", "sub", "start")
    rect(0, 28, 22.5, 18, "top")
    a(f'<rect x="{ix - 0.8*S}" y="{iy + 33.5*S}" width="{7.5*S}" height="{7*S}" fill="#555" rx="3"/>')
    text(13, 32.8, "ESP32-C3", "lbl b")
    text(13, 35, "on 2 spacers,", "sub")
    text(13, 36.8, "BMI160 glued", "sub")
    text(13, 38.6, "to the floor", "sub")
    text(13, 40.4, "underneath", "sub")
    a(f'<rect class="ant" x="{ix + 17.5*S}" y="{iy + 28.5*S}" width="{9.5*S}" height="{17*S}"/>')
    text(22.2, 47.2 - 0.0, "", "sub")
    text(37.5, 37, "power", "lbl b")
    text(37.5, 39, "board", "lbl b")
    text(37.5, 41, "(map 3)", "sub")
    # cutouts on the walls
    a(f'<text class="sub" x="{bx + 2}" y="{by + 50*S + 18}">◄ USB-C cutout in the left wall</text>')

    # legend for top view
    lx, ly = bx, by + 50 * S + 44
    leg = [("bat", "on the floor (steel plate)"), ("bmi", "BMI160, epoxied flat to the plate"),
           ("top", "upper layer, LEDs show through the lid"), ("pb", "perfboard power board"),
           ("sp", "spacer (3 perfboard offcuts glued)")]
    for i, (cls, s) in enumerate(leg):
        yy = ly + i * 20
        a(f'<rect class="{cls}" x="{lx}" y="{yy - 11}" width="18" height="13" rx="2"/>')
        a(f'<text class="sub" x="{lx + 26}" y="{yy}">{s}</text>')
    yy = ly + len(leg) * 20
    a(f'<rect class="ant" x="{lx}" y="{yy - 11}" width="18" height="13"/>')
    a(f'<text class="sub" x="{lx + 26}" y="{yy}">C3 antenna end: keep metal and tall parts out</text>')

    # ---- side view (section through the bottom half, looking from below), 8 px/mm
    sx, sy = 540, 70
    a(f'<text class="ttl" x="{sx}" y="40">2. Heights (side view, 1.5 × the scale of the top view)</text>')
    Z = 16.0  # px per mm
    base = sy + 15 * Z + 10
    # box section 0..47 mm wide drawn at 16 px/mm would be 750 px: too wide; use 12
    Z = 12.0
    base = sy + 15 * Z + 20

    def zr(x, w, z0, z1, cls, label=None, sub=None):
        a(f'<rect class="{cls}" x="{sx + x*Z:.1f}" y="{base - z1*Z:.1f}" width="{w*Z:.1f}" height="{(z1-z0)*Z:.1f}" rx="1.5"/>')
        if label:
            a(f'<text class="sub" x="{sx + (x + w/2)*Z:.1f}" y="{base - (z0+z1)/2*Z + 4:.1f}" text-anchor="middle">{label}</text>')

    a(f'<rect class="wall" x="{sx - WALL*Z}" y="{base - 0}" width="{(IN_W + 2*WALL)*Z}" height="{1.0*Z}"/>')
    a(f'<rect class="wall" x="{sx - WALL*Z}" y="{base - 13*Z}" width="{WALL*Z}" height="{13*Z}"/>')
    a(f'<rect class="wall" x="{sx + IN_W*Z}" y="{base - 13*Z}" width="{WALL*Z}" height="{13*Z}"/>')
    a(f'<line x1="{sx - WALL*Z}" y1="{base - 13*Z}" x2="{sx + (IN_W+WALL)*Z}" y2="{base - 13*Z}" stroke="#1f5fbf" stroke-width="2" stroke-dasharray="6 4"/>')
    a(f'<text class="sub" x="{sx + IN_W*Z - 4}" y="{base - 13*Z - 6}" text-anchor="end">clear lid (13 mm inside)</text>')
    zr(0, IN_W, 0, 1.0, "floor")
    a(f'<text class="sub" x="{sx + 2}" y="{base + 1.0*Z + 14}">steel plate + magnets in the floor</text>')
    zr(0.5, 3, 1.0, 5.5, "sp")
    zr(20.5, 2, 1.0, 5.5, "sp")
    zr(4, 16, 1.0, 3.0, "bmi", "BMI160")
    zr(0, 22.5, 5.5, 6.5, "top")
    zr(-0.8, 7.5, 6.5, 9.7, "floor", "USB-C")
    zr(9, 4, 6.5, 7.8, "floor")
    a(f'<text class="sub" x="{sx + 14*Z}" y="{base - 8.6*Z}" text-anchor="start">ESP32-C3 (top ≈ 9.7 mm)</text>')
    zr(28.5, 18, 1.0, 2.6, "pb")
    for cx in (31, 34.5, 38):
        zr(cx, 2.5, 2.6, 5.4, "floor")
    zr(40.5, 2.6, 2.6, 11.2, "floor")
    zr(43.5, 2.6, 2.6, 11.2, "floor")
    a(f'<text class="sub" x="{sx + 37.5*Z}" y="{base - 6.6*Z}" text-anchor="middle">power board</text>')
    a(f'<text class="sub" x="{sx + 40*Z}" y="{base - 9.5*Z}" text-anchor="end">standing ≈ 11 mm</text>')
    # height scale
    for zz in (0, 5, 10, 13):
        a(f'<text class="sub" x="{sx + (IN_W + WALL)*Z + 6}" y="{base - zz*Z + 4}">{zz} mm</text>')
    yb = base + 46
    a(f'<text class="note" x="{sx}" y="{yb}">The top half is the same idea: battery 6 mm on the plate, TP4056</text>')
    a(f'<text class="note" x="{sx}" y="{yb+18}">on double-sided tape on top of it (≈ 11.8 mm with its USB socket),</text>')
    a(f'<text class="note" x="{sx}" y="{yb+36}">switch body through the right wall, centred about 8.5 mm up.</text>')

    # ---- perfboard hole map
    px0, py0 = 540, 520
    P = 34.0  # px per pitch
    a(f'<text class="ttl" x="{px0}" y="{py0 - 90}">3. Power board: 7 × 7 holes, component side, row 0 toward the battery</text>')
    gx, gy = px0 + 40, py0 + 10

    def hp(c, r):
        return gx + c * P, gy + r * P

    a(f'<rect class="pb" x="{gx - P*0.6}" y="{gy - P*0.6}" width="{P*(COLS-1) + P*1.2}" height="{P*(ROWS-1) + P*1.2}" rx="4"/>')
    for c in range(COLS):
        x, _ = hp(c, 0)
        a(f'<text class="sub" x="{x}" y="{gy - P*0.75}" text-anchor="middle">{c}</text>')
    for r in range(ROWS):
        _, y = hp(0, r)
        a(f'<text class="sub" x="{gx - P*0.8}" y="{y + 4}" text-anchor="end">{r}</text>')
    # bridges
    for (h1, h2) in BRIDGES:
        x1, y1 = hp(*h1)
        x2, y2 = hp(*h2)
        a(f'<line x1="{x1}" y1="{y1}" x2="{x2}" y2="{y2}" stroke="#b08a3a" stroke-width="9" stroke-linecap="round"/>')
    for c, r in itertools.product(range(COLS), range(ROWS)):
        x, y = hp(c, r)
        a(f'<circle class="hole" cx="{x}" cy="{y}" r="6"/>')
    for (h1, h2) in JUMPERS:
        x1, y1 = hp(*h1)
        x2, y2 = hp(*h2)
        a(f'<path d="M{x1},{y1} C{x1 + 40},{y1 + 70} {x2 - 60},{y2 + 40} {x2},{y2}" fill="none" stroke="#222" stroke-width="2.5" stroke-dasharray="7 4"/>')
    # parts
    for name, p in PARTS.items():
        pts = [hp(*h) for h, _ in p["leads"]]
        if p["kind"] in ("lying", "diode"):
            (x1, y1), (x2, y2) = pts[0], pts[-1]
            fill = "#d7b48a" if p["kind"] == "lying" else "#333"
            a(f'<line x1="{x1}" y1="{y1}" x2="{x2}" y2="{y2}" stroke="#777" stroke-width="2"/>')
            lo, hi = min(x1, x2), max(x1, x2)
            a(f'<rect x="{lo + P*0.55}" y="{y1 - 8}" width="{hi - lo - P*1.1}" height="16" rx="7" fill="{fill}" stroke="#222"/>')
            if p["kind"] == "diode":
                sx_ = hi - P * 0.55 - 7
                a(f'<rect x="{sx_}" y="{y1 - 8}" width="5" height="16" fill="#ddd"/>')
                a(f'<text class="sub" x="{(lo+hi)/2 - 4}" y="{y1 + 4}" text-anchor="middle" fill="#fff" style="fill:#fff">{name}</text>')
            else:
                a(f'<text class="sub" x="{(lo+hi)/2}" y="{y1 + 4}" text-anchor="middle">22 Ω</text>')
        elif p["kind"] == "to92":
            (x1, y1), _, (x3, _) = pts
            a(f'<path d="M{x1 - 12},{y1 + 6} L{x3 + 12},{y1 + 6} L{x3 + 12},{y1 - 2} A{(x3 - x1)/2 + 12},14 0 0 0 {x1 - 12},{y1 - 2} Z" fill="#333" stroke="#111"/>')
            for (x, y), lab in zip(pts, "EBC"):
                a(f'<text class="sub" x="{x}" y="{y + 1}" text-anchor="middle" style="fill:#fff;font-weight:bold">{lab}</text>')
        else:  # standing
            (x1, y1), (x2, y2) = pts
            a(f'<line x1="{x1}" y1="{y1}" x2="{x2}" y2="{y2}" stroke="#777" stroke-width="2.5"/>')
            a(f'<circle cx="{x1}" cy="{y1}" r="10" fill="#d7b48a" stroke="#222"/>')
            a(f'<circle cx="{x2}" cy="{y2}" r="4" fill="#777"/>')
    # standing labels
    a(f'<text class="sub" x="{hp(1.5,1)[0]}" y="{hp(0,1)[1] - 14}" text-anchor="middle">100k</text>')
    a(f'<text class="sub" x="{hp(2,2)[0]}" y="{hp(0,2)[1] + 4}" text-anchor="middle">100k</text>')
    a(f'<text class="sub" x="{hp(5,5)[0] - 16}" y="{hp(5,5.5)[1] + 4}" text-anchor="end">220</text>')
    a(f'<text class="sub" x="{hp(6,6)[0] + 16}" y="{hp(6,6)[1] + 4}">2.2k</text>')
    # pads
    for (c, r), (net, dest) in PADS.items():
        x, y = hp(c, r)
        a(f'<circle cx="{x}" cy="{y}" r="7" fill="{NET_COLOUR[net]}" stroke="#111"/>')
    # pad labels outside the board
    lab = {
        (0, 0): ("to OUT−", "up"), (2, 0): ("to OUT+", "up"), (3, 0): ("to IN+", "up2"),
        (0, 3): ("to C3 GND", "left"), (1, 3): ("to C3 GPIO4", "left2"),
        (3, 4): ("to C3 5V", "left3"), (0, 5): ("from switch", "left"),
    }
    for (c, r), (s, where) in lab.items():
        x, y = hp(c, r)
        col = NET_COLOUR[PADS[(c, r)][0]]
        if where.startswith("up"):
            ty = gy - P * 1.3 - (14 if where == "up2" else 0)
            a(f'<line x1="{x}" y1="{y - 7}" x2="{x}" y2="{ty + 4}" stroke="{col}" stroke-width="2.5"/>')
            a(f'<text class="sub b" x="{x}" y="{ty}" text-anchor="middle" style="fill:{col}">{s}</text>')
        else:
            tx = gx - P * 1.25
            ty = y + 4 + {"left": 0, "left2": -P * 0.5, "left3": 0}[where]
            path = f'M{x - 7},{y} L{tx + 4},{ty - 4}'
            a(f'<path d="{path}" fill="none" stroke="{col}" stroke-width="2.5"/>')
            a(f'<text class="sub b" x="{tx}" y="{ty}" text-anchor="end" style="fill:{col}">{s}</text>')

    # legend for map
    mx, my = gx + P * 6 + 50, gy - 4
    rows = [
        ('<line x1="0" y1="-4" x2="22" y2="-4" stroke="#b08a3a" stroke-width="9" stroke-linecap="round"/>',
         "solder bridge (copper side)"),
        ('<line x1="0" y1="-4" x2="22" y2="-4" stroke="#222" stroke-width="2.5" stroke-dasharray="7 4"/>',
         "insulated jumper, copper side (GND)"),
        ('<rect x="2" y="-12" width="20" height="14" rx="6" fill="#d7b48a" stroke="#222"/>',
         "resistor lying flat"),
        ('<rect x="2" y="-12" width="20" height="14" rx="6" fill="#333"/><rect x="16" y="-12" width="4" height="14" fill="#ddd"/>',
         "diode, stripe on the right"),
        ('<circle cx="10" cy="-5" r="8" fill="#d7b48a" stroke="#222"/><circle cx="24" cy="-5" r="3" fill="#777"/>',
         "resistor standing (body / bent lead)"),
        ('<circle cx="11" cy="-5" r="6" fill="#d9480f" stroke="#111"/>', "wire pad"),
    ]
    for i, (g, s) in enumerate(rows):
        yy = my + i * 26
        a(f'<g transform="translate({mx},{yy})">{g}</g>')
        a(f'<text class="sub" x="{mx + 34}" y="{yy}">{s}</text>')
    nx, ny = mx, my + len(rows) * 26 + 10
    for i, s in enumerate([
        "S8550: flat face toward row 6.",
        "Check before power:",
        "• (4,5) D1 stripe and (4,6) D2 stripe",
        "  are neighbours: NOT joined.",
        "• (2,1) and (3,1): NOT joined.",
        "• 3 × 22 Ω side by side get warm",
        "  while charging: far end of the",
        "  board from the battery.",
    ]):
        a(f'<text class="note" x="{nx}" y="{ny + i*18}">{s}</text>')

    # ---- notes, bottom left
    tx, ty = 40, 790
    notes = [
        "Why this arrangement",
        "• The battery is the biggest part, so it takes the whole top half; the TP4056 rides on it so both its LEDs show.",
        "• The BMI160 must be glued flat to the steel plate. The C3 does not, so it sits over the sensor on two spacers: the six",
        "  sensor wires are then 1 to 2 cm long and the C3's LED is right under the lid. Its USB-C lines up with a cutout in the left wall.",
        "• The C3's antenna end (away from the USB) points at the gap before the power board: no metal or tall parts within 5 mm.",
        "• The toggle switch is the bulkiest part inside (about 13 × 8 × 15 mm with its pins). Mount it on the wall that faces away",
        "  from your forearm and thighs; its pins reach over the end of the battery, so tape them.",
        "• Everything small goes on one 7 × 7-hole perfboard piece, cut from the big board with a knife (score both sides, snap).",
        "  Glue it down on Kapton; put a dab of hot glue on the standing resistors and the transistor: the bell shakes hard.",
        "• Measured for the 50 × 50 × 15 mm box in the guide. If your box is bigger, keep the same neighbours and spread out.",
    ]
    for i, s in enumerate(notes):
        cls = "ttl" if i == 0 else "note"
        a(f'<text class="{cls}" x="{tx}" y="{ty + i*20}">{s}</text>')
    a('</svg>')
    return "\n".join(out)


def main() -> int:
    errors = check_board() + check_box()
    for e in errors:
        print("ERROR:", e)
    if errors:
        return 1
    path = pathlib.Path(__file__).with_name("layout.svg")
    path.write_text(svg() + "\n", encoding="utf-8")
    print("nets OK, no overlaps; wrote", path)
    return 0


if __name__ == "__main__":
    sys.exit(main())
