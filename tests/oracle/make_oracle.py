"""Write the Kotlin port's test fixtures: inputs and expected outputs of the Python analysis.

    PYTHONPATH=. python tests/oracle/make_oracle.py OUT_DIR

For every scenario of ``scenarios.py`` this writes ``OUT_DIR/<name>/`` (see the Kotlin
``Oracle`` object for how the files are read). Everything is computed from the recording read
back from the written ``run.pkraw``, so Python and Kotlin start from the same bytes. All seeds
are fixed; no timestamps or absolute paths are written, so two runs give identical files.
"""
from __future__ import annotations

import contextlib
import io
import json
import os
import shutil
import struct
import sys
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(HERE.parent))  # tests/: test_live.feed_all / live_for

from scenarios import SCENARIOS  # noqa: E402
from test_live import feed_all, live_for  # noqa: E402

from powerkettle.__main__ import analyse, info  # noqa: E402
from powerkettle.anchors import AnchorConfig, detect_anchors_and_forwards, refine_rests  # noqa: E402
from powerkettle.bell import BellProfile  # noqa: E402
from powerkettle.calibration import CalibrationConfig, CalibrationError, calibrate  # noqa: E402
from powerkettle.imu import scale_run  # noqa: E402
from powerkettle.integrate import power, segment_position, segment_velocity  # noqa: E402
from powerkettle.kinematics import com_acceleration  # noqa: E402
from powerkettle.orientation import estimate_orientation  # noqa: E402
from powerkettle.pipeline import (AnalysisConfig, _jsonable, analyse_run, calibrate_run,  # noqa: E402
                                  motion_stages)
from powerkettle.rawlog import (RawRecord, Run, read_rawlog, to_recording,  # noqa: E402
                                write_rawlog)
from powerkettle.simulate import Truth, simulate  # noqa: E402

PACKET_SAMPLES = 19
MARKER_LEAD_SAMPLES = 400  # a set's marker is tapped this long (1 s at 400 Hz) before it starts


# ------------------------------------------------------------------------------------ writers
def write_json(path: Path, obj) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(_jsonable(obj), allow_nan=False, indent=1) + "\n", encoding="utf-8")


def write_npy(path: Path, a, dtype: str = "<f8") -> None:
    """Booleans as uint8, floats as <f8, integers as <i8 (`dtype` says which)."""
    path.parent.mkdir(parents=True, exist_ok=True)
    np.save(path, np.ascontiguousarray(np.asarray(a).astype(dtype)))


def write_pkraw(path: Path, run: Run, markers: list[tuple[int, str]]) -> None:
    """Write `run` as a .pkraw recording: 1 Hz status records with the streaming flag, IMU packets
    of at most PACKET_SAMPLES consecutive samples (a packet never spans a removed stretch, so
    that becomes a gap in ``first_index``), and `markers` ([(sample index, text)])."""
    pt = run.packet_times
    ms0, i0 = float(pt[0, 0]), float(pt[0, 1])

    def phone_ms(i):  # phone-clock time of sample i
        return ms0 + 1000.0 * (i - i0) / run.rate_hz

    recs = []
    for st in run.statuses:  # statuses keep flags=1 (streaming): needed for the rate
        recs.append(RawRecord(2, phone_ms(st.sample_index), struct.pack(
            "<BBHHBBHhIIQ", st.version, st.flags, st.battery_mv, st.odr_hz, st.acc_range_g, 0,
            st.gyro_range_dps, st.temp_raw, st.dropped_samples, st.sample_index, st.time_us)))
    idx = run.sample_index
    breaks = np.flatnonzero(np.diff(idx) != 1) + 1
    k = 0
    for lo_run, hi_run in zip(np.r_[0, breaks], np.r_[breaks, len(idx)]):
        for lo in range(lo_run, hi_run, PACKET_SAMPLES):
            samples = run.raw[lo:min(lo + PACKET_SAMPLES, hi_run)]
            first = int(idx[lo])
            j = max(0, int(np.searchsorted(pt[:, 1], first, side="right")) - 1)
            ms = float(pt[j, 0]) + 1000.0 * (first - pt[j, 1]) / run.rate_hz
            recs.append(RawRecord(1, ms, struct.pack("<HIBB", k & 0xFFFF, first, len(samples), 0)
                                  + samples.astype("<i2").tobytes()))
            k += 1
    recs += [RawRecord(3, phone_ms(i), text.encode("utf-8")) for i, text in markers]
    recs.sort(key=lambda r: r.phone_ms)
    write_rawlog(path, {"app": "powerkettle-oracle", "v": 1}, recs)


def default_markers(truth: Truth) -> list[tuple[int, str]]:
    """A rest marker at sample 0 and one per set, MARKER_LEAD_SAMPLES before it starts."""
    marks = [(0, "rest")]
    for a, b in truth.sets:
        rep = next((r for r in truth.reps if a <= r.i_low <= b), None)
        text = "other" if rep is None else (
            f"snatch {rep.hand}" if rep.kind == "snatch" else
            "swing 2H" if rep.kind == "swing" else rep.kind)
        marks.append((max(0, a - MARKER_LEAD_SAMPLES), text))
    return marks


# ------------------------------------------------------------------------------------ stages
def write_motion_arrays(d: Path, q, bias, kin, v, pos, P) -> None:
    write_npy(d / "q.npy", q)
    write_npy(d / "bias.npy", bias)
    write_npy(d / "a_com.npy", kin.a_com)
    write_npy(d / "omega_w.npy", kin.omega_w)
    write_npy(d / "alpha_w.npy", kin.alpha_w)
    write_npy(d / "f_norm.npy", kin.f_norm)
    write_npy(d / "v.npy", v)
    write_npy(d / "pos.npy", pos)
    write_npy(d / "P.npy", P)


def write_stages(d: Path, imu, bell: BellProfile) -> None:
    """The chain of tests/sim_pipeline.run_stages on `imu`, with the stretches / forwards."""
    acfg = AnchorConfig()
    calib = calibrate(imu, bell)
    q, bias = estimate_orientation(imu, calib, return_bias=True)
    kin = com_acceleration(imu, q, calib, bias)
    raw_anchors, stretches = detect_anchors_and_forwards(imu, q, kin, calib, acfg)
    v = segment_velocity(kin.a_com, imu.t, raw_anchors)
    pos = segment_position(v, imu.t, raw_anchors)
    anchors = refine_rests(raw_anchors, pos, acfg)
    v = segment_velocity(kin.a_com, imu.t, anchors)
    pos = segment_position(v, imu.t, anchors)
    P = power(kin.a_com, v, bell.mass_kg)
    write_motion_arrays(d, q, bias, kin, v, pos, P)
    write_json(d / "raw_anchors.json", [[a.i0, a.i1, a.kind] for a in raw_anchors])
    write_json(d / "anchors.json", [[a.i0, a.i1, a.kind] for a in anchors])
    write_json(d / "stretches.json", [{"s0": s.s0, "s1": s.s1, "hint": s.hint,
                                        "forward": s.forward} for s in stretches])


def error_of(e: Exception) -> dict:
    return {"error": str(e)}


def calibration_json(calib, warnings: list[str]) -> dict:
    return {"gyro_bias": calib.gyro_bias, "up_s": calib.up_s, "out_s": calib.out_s,
            "lever_arm_s": calib.lever_arm_s, "q0": calib.q0,
            "still": [calib.still.start, calib.still.stop], "g_measured": calib.g_measured,
            "warnings": warnings}


def captured(fn, *args) -> str:
    buf = io.StringIO()
    with contextlib.redirect_stdout(buf):
        fn(*args)
    return buf.getvalue()


# ------------------------------------------------------------------------------------ scenario
def write_scenario(out: Path, name: str) -> None:
    sc = SCENARIOS[name]
    d = out / name
    shutil.rmtree(d, ignore_errors=True)  # no stale files from an earlier run
    d.mkdir(parents=True)
    bell = BellProfile()
    run0, truth = simulate(sc.moves, bell, sc.config)
    run0, truth = sc.post(run0, truth)
    markers = sc.markers(run0, truth) if sc.markers else default_markers(truth)
    write_pkraw(d / "run.pkraw", run0, markers)

    # Everything below starts from the written bytes.
    rec = to_recording(read_rawlog(d / "run.pkraw"))
    run = rec.runs[0]
    write_json(d / "recording.json", {
        "runs": [{"n": len(r.sample_index), "first_index": int(r.sample_index[0]),
                  "rate_hz": r.rate_hz, "rate_estimated": r.rate_estimated,
                  "acc_range_g": r.acc_range_g, "gyro_range_dps": r.gyro_range_dps,
                  "gaps": [list(g) for g in r.gaps], "n_statuses": len(r.statuses)}
                 for r in rec.runs],
        "markers": [[ms, text] for ms, text in rec.markers],
        "events": [[ms, ev] for ms, ev in rec.events]})

    imu = scale_run(run)
    write_npy(d / "imu/t.npy", imu.t)
    write_npy(d / "imu/acc.npy", imu.acc)
    write_npy(d / "imu/gyro.npy", imu.gyro)
    write_npy(d / "imu/valid.npy", imu.valid, "u1")
    write_npy(d / "imu/saturated.npy", imu.saturated, "u1")

    cfg = AnalysisConfig()
    try:
        calib, imu_c, warnings = calibrate_run(imu, bell, CalibrationConfig(), None)
    except CalibrationError as e:
        write_json(d / "calibration.json", error_of(e))
    else:
        write_json(d / "calibration.json", calibration_json(calib, warnings))
        write_stages(d / "stages", imu, bell)
        m = motion_stages(imu_c, calib, bell, cfg)
        write_motion_arrays(d / "motion", m.q, m.bias, m.kin, m.v, m.pos, m.P)
        write_npy(d / "motion/suspect.npy", m.suspect, "u1")
        write_json(d / "motion/anchors.json", [[a.i0, a.i1, a.kind] for a in m.anchors])

    try:
        res = analyse_run(run, bell, cfg)
    except CalibrationError as e:
        write_json(d / "result.json", error_of(e))
        write_json(d / "paths.json", error_of(e))
    else:
        write_json(d / "result.json", res.summary())
        write_json(d / "paths.json", [r.path for s in res.sets for r in s.reps])

    live = live_for(run)
    events, _ = feed_all(live, run)
    write_json(d / "live_events.json", [[i, e] for i, e in events])
    try:
        write_json(d / "live_finish.json", live.finish().summary())
    except CalibrationError as e:
        write_json(d / "live_finish.json", error_of(e))

    write_json(d / "truth.json", {
        "reps": [{"i_low": r.i_low, "i_top": r.i_top, "i_top_end": r.i_top_end, "i_end": r.i_end,
                  "kind": r.kind, "hand": r.hand, "power_w": r.power_w, "apex_m": r.apex_m,
                  "peak_velocity": r.peak_velocity}
                 for r in truth.reps],
        "sets": [list(s) for s in truth.sets]})

    # the simulator's orientation truth (rows align with the IMU rows unless `post` cut samples)
    write_npy(d / "truth/quat_ws.npy", truth.quat_ws)
    write_npy(d / "truth/omega_w.npy", truth.omega_w)
    write_npy(d / "truth/acc.npy", truth.acc)  # COM acceleration, simulator world
    write_npy(d / "truth/vel.npy", truth.vel)  # COM velocity, simulator world
    write_npy(d / "truth/pos.npy", truth.pos)  # COM position, simulator world
    write_npy(d / "truth/theta.npy", truth.theta)  # sagittal tilt of bell-up, simulator world
    write_json(d / "truth/anchor_windows.json", [list(w) for w in truth.anchor_windows])
    write_json(d / "truth/forward_w.json", truth.forward_w)
    write_json(d / "truth/gyro_bias_s.json", truth.gyro_bias_s)

    # The command line sees the file name only, so no absolute path ends up in the text.
    here = os.getcwd()
    os.chdir(d)
    try:
        (d / "info.txt").write_text(captured(lambda p: print(info(p)), "run.pkraw"),
                                    encoding="utf-8")
        (d / "analyse.txt").write_text(captured(analyse, "run.pkraw"), encoding="utf-8")
    finally:
        os.chdir(here)


def main(argv: list[str]) -> int:
    if len(argv) != 2:
        print("usage: make_oracle.py OUT_DIR", file=sys.stderr)
        return 2
    out = Path(argv[1])
    for name in SCENARIOS:
        write_scenario(out, name)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
