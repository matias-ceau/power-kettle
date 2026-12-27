"""The oracle's scenario list: deterministic simulated sessions, each ``(moves, SimConfig, post)``.

``post(run, truth) -> (run, truth)`` edits the simulated run (removes samples, crops). An optional
fourth field ``markers(run, truth)`` replaces the default marker plan of ``make_oracle``.
"""
from __future__ import annotations

import dataclasses
from typing import Callable, NamedTuple

import numpy as np

from powerkettle.rawlog import Run
from powerkettle.simulate import (Hold, LieOnSide, PartialRep, Rest, SimConfig, Snatch, Swing,
                                  TableLift, Truth, crop)

Post = Callable[[Run, Truth], tuple[Run, Truth]]


class Scenario(NamedTuple):
    moves: list
    config: SimConfig
    post: Post
    markers: Callable[[Run, Truth], list[tuple[int, str]]] | None = None


def _identity(run: Run, truth: Truth) -> tuple[Run, Truth]:
    return run, truth


def remove_samples(run: Run, lo: int, hi: int) -> Run:
    """`run` without rows [lo, hi) (sensor indices keep their values, so the removed stretch is a
    gap in ``first_index``, as lost packets would be)."""
    keep = np.r_[0:lo, hi:len(run.sample_index)]
    gap = (int(run.sample_index[lo - 1]), int(run.sample_index[hi]))
    return dataclasses.replace(run, sample_index=run.sample_index[keep], raw=run.raw[keep],
                               gaps=sorted(run.gaps + [gap]))


def _fourth_left_pull(seconds: float) -> Post:
    """Remove `seconds` of samples centred in the middle of the pull of the fourth left-hand
    snatch rep."""
    def post(run: Run, truth: Truth) -> tuple[Run, Truth]:
        reps = [r for r in truth.reps if r.kind == "snatch" and r.hand == "L"]
        rep = reps[3]
        n = round(seconds * SimConfig().fs)
        lo = (rep.i_low + rep.i_top) // 2 - n // 2
        return remove_samples(run, lo, lo + n), truth
    return post


def _swing_mid_gap(n: int) -> Post:
    """Remove `n` samples from the middle of the third rep (test_orientation's mid-swing gap:
    short enough to be bridged by interpolation, the samples stay invalid)."""
    def post(run: Run, truth: Truth) -> tuple[Run, Truth]:
        tr = truth.reps[2]
        lo = (tr.i_low + tr.i_top) // 2
        return remove_samples(run, lo, lo + n), truth
    return post


def _descent_gap(rep: int, n: int) -> Post:
    """Remove `n` samples centred in the descent (top to next low) of rep `rep`: a gap too long to
    bridge, so the orientation across it is held and the tilt after it is corrected. Not at a θ
    extremum: over the held samples θ is constant up to rounding, and the top or low of an
    extremum swallowed by the gap would be decided by that rounding."""
    def post(run: Run, truth: Truth) -> tuple[Run, Truth]:
        tr = truth.reps[rep]
        lo = (tr.i_top_end + tr.i_end) // 2 - n // 2
        return remove_samples(run, lo, lo + n), truth
    return post


def truncate(run: Run, truth: Truth, n: int) -> tuple[Run, Truth]:
    """`run` and `truth` without the samples from row `n` on (a recording that stops there)."""
    keep = run.sample_index < n
    pt = run.packet_times[run.packet_times[:, 1] < n]
    run2 = dataclasses.replace(run, sample_index=run.sample_index[keep], raw=run.raw[keep],
                               gaps=[g for g in run.gaps if g[1] < n], packet_times=pt)
    truth2 = dataclasses.replace(
        truth, reps=[r for r in truth.reps if r.i_end < n],
        sets=[(a, min(b, n - 1)) for a, b in truth.sets if a < n])
    return run2, truth2


def _crop_mid_first_left_set(run: Run, truth: Truth) -> tuple[Run, Truth]:
    """A recording that starts in the middle of the first left-hand set (a reconnect with no rest
    before it) and stops 1 s after that set ends: it holds no still window, so calibration
    fails. (Cropping alone would keep the 6 s rest after the set, a valid calibration window.)"""
    lefts = [r for r in truth.reps if r.kind == "snatch" and r.hand == "L"]
    first = lefts[0]
    a, b = next(s for s in truth.sets if s[0] <= first.i_low <= s[1])
    in_set = [r for r in lefts if a <= r.i_low <= b]
    mid = (in_set[0].i_low + in_set[-1].i_low) // 2
    run, truth = crop(run, truth, mid / truth.fs_true)
    return truncate(run, truth, truth.sets[0][1] + round(truth.fs_true) + 1)


def _demo_markers(run: Run, truth: Truth) -> list[tuple[int, str]]:
    """The validate notebook's marker plan (a table lift tap, then one per set)."""
    first_move = next(i1 for _, i1, kind in truth.anchor_windows if kind == "rest")
    marks = [(0, "rest"), (first_move - 400, "table lift 74cm")]
    for (i_start, _), text in zip(truth.sets, ["swing 2H", "snatch L", "snatch R"]):
        marks.append((i_start - 400, text))
    return marks


SNATCH_LR = [Rest(3), Snatch(8, "L"), Rest(6), Snatch(8, "R"), Hold(3), Rest(4)]
TREMOR_HOLD = [Rest(3), Snatch(2, "R"), Hold(5), Rest(4)]
HANDS = [Rest(3), Snatch(4, "R"), Rest(4), Snatch(4, "L"), Rest(4), Swing(3), Rest(3)]
PIPELINE = [Rest(3), Snatch(8, "L"), Rest(6), Swing(10), Rest(6), Snatch(8, "R"), Rest(3)]
SWING_SNATCH = [Rest(3), Swing(12), Rest(5), Snatch(10, "R"), Rest(3)]
CALIBRATION_LATE = [Rest(0.5), Swing(10), Rest(3), Swing(3), Rest(3)]  # still window after a set
# test_live's sessions: LONG (10 minutes) and SHORT
LIVE_BLOCK = [Snatch(10, "L"), Rest(25), Swing(15), Rest(25), Snatch(10, "R"), Hold(3), Rest(25)]
LIVE_LONG = ([Rest(3)] + LIVE_BLOCK * 4
             + [Swing(12, cadence_s=1.0), Rest(20), PartialRep(), Rest(10)])
LIVE_SHORT = [Rest(3), Snatch(5, "L"), Rest(6), Swing(6), Rest(4)]


def _yaw_session(cal: float, mid: float, end: float) -> list:
    """test_pipeline's parked-yaw session: the bell parked turned by these yaws (degrees) at the
    calibration rest, between the sets and at the end."""
    return [Rest(3, yaw_deg=cal), Swing(10), Rest(5, yaw_deg=mid), Snatch(8, "R"),
            Rest(3, yaw_deg=end)]


SCENARIOS: dict[str, Scenario] = {
    "swings": Scenario([Rest(3), Swing(10), Rest(4)], SimConfig(), _identity),
    "snatch_lr": Scenario(SNATCH_LR, SimConfig(), _identity),
    "mixed_demo": Scenario([Rest(6), TableLift(0.74), Rest(6), Swing(10), Rest(10),
                            Snatch(8, "L"), Rest(10), Snatch(8, "R"), Hold(5), Rest(6)],
                           SimConfig(), _identity, _demo_markers),
    "partial": Scenario([Rest(3), Swing(6), Rest(4), PartialRep(), Rest(4)], SimConfig(),
                        _identity),
    "gap_bridged": Scenario(SNATCH_LR, SimConfig(), _fourth_left_pull(0.1)),
    "gap_pull": Scenario(SNATCH_LR, SimConfig(), _fourth_left_pull(0.4)),
    # test_orientation's simulator sessions (tilt error, working bias, backwards integration)
    "orientation_session": Scenario([Rest(3), Snatch(10, "R"), Rest(10), Swing(10), Rest(3)],
                                    SimConfig(), _identity),
    "gap_swing": Scenario([Rest(3), Swing(6), Rest(3)], SimConfig(), _swing_mid_gap(40)),
    "start_moving": Scenario([Rest(0.5), Swing(6), Rest(3), Swing(2), Rest(2)], SimConfig(),
                             _identity),
    "clock_scale": Scenario([Rest(3), Swing(6), Rest(4), Snatch(6, "R"), Rest(4)],
                            SimConfig(clock_error=-0.01, acc_scale=1.03, mount_angle_deg=120,
                                      seed=5), _identity),
    "no_still": Scenario(SNATCH_LR, SimConfig(), _crop_mid_first_left_set),
    # test_anchors' simulator sessions (anchor matching against truth/anchor_windows.json)
    "anchors_main": Scenario([Rest(3), Snatch(10, "L"), Rest(8), Swing(15), Rest(8),
                              Snatch(10, "R"), Rest(3)], SimConfig(), _identity),
    "hold_after_snatch": Scenario([Rest(3), Snatch(5, "R"), Hold(5), Rest(4)], SimConfig(),
                                  _identity),
    "lie_on_side": Scenario([Rest(3), Swing(5), LieOnSide(10), Snatch(5, "R"), Rest(3)],
                            SimConfig(), _identity),
    "tremor_free_hold": Scenario([Rest(3), Snatch(3, "R"), Hold(3), Rest(3)],
                                 SimConfig(tremor_amp=0.0), _identity),
    "parked_yaw": Scenario([Rest(3), Snatch(6, "L"), Rest(5, yaw_deg=120.0), Swing(8), Rest(3)],
                           SimConfig(), _identity),
    # test_tremor_rms_floor_rest_vs_hold: the same session with the box mounted four ways
    "tremor_mount_m30": Scenario(TREMOR_HOLD, SimConfig(mount_angle_deg=-30.0), _identity),
    "tremor_mount_0": Scenario(TREMOR_HOLD, SimConfig(mount_angle_deg=0.0), _identity),
    "tremor_mount_30": Scenario(TREMOR_HOLD, SimConfig(mount_angle_deg=30.0), _identity),
    "tremor_mount_90": Scenario(TREMOR_HOLD, SimConfig(mount_angle_deg=90.0), _identity),
    # test_integrate's simulator sessions that no scenario above covers
    "float_residual": Scenario([Rest(3), Swing(15), Rest(3)], SimConfig(float_residual_speed=0.15),
                               _identity),
    "table_lift": Scenario([Rest(3), TableLift(0.74), Rest(3)], SimConfig(), _identity),
    # test_reps' / test_paths' / test_classify's simulator sessions
    "reps_main": Scenario([Rest(3), Snatch(8, "L"), Rest(6), Swing(12), Rest(6), Snatch(8, "R"),
                           Rest(6), PartialRep(), Rest(3)], SimConfig(), _identity),
    "empty_set": Scenario([Rest(3), Swing(0), Rest(4), Snatch(3, "R"), Rest(3)], SimConfig(),
                          _identity),
    "paths_heading": Scenario([Rest(3), Snatch(8, "L"), Rest(6), Swing(12), Rest(6)],
                              SimConfig(heading_deg=37.0), _identity),
    "hands_pos": Scenario(HANDS, SimConfig(right_hand_twist_sign=1), _identity),
    "hands_neg": Scenario(HANDS, SimConfig(right_hand_twist_sign=-1), _identity),
    # test_pipeline's / test_physics' simulator sessions (gaps, crops and edits are made by the
    # Kotlin tests on the recorded run)
    "pipeline_main": Scenario(PIPELINE, SimConfig(), _identity),
    "swing_snatch": Scenario(SWING_SNATCH, SimConfig(), _identity),
    "acc_scale_095": Scenario(SWING_SNATCH, SimConfig(acc_scale=0.95), _identity),
    "acc_scale_097": Scenario(SWING_SNATCH, SimConfig(acc_scale=0.97), _identity),
    "acc_scale_103": Scenario(SWING_SNATCH, SimConfig(acc_scale=1.03), _identity),
    "acc_scale_105": Scenario(SWING_SNATCH, SimConfig(acc_scale=1.05), _identity),
    "low_residual_015": Scenario(SWING_SNATCH, SimConfig(low_residual_speed=0.15), _identity),
    "low_residual_030": Scenario(SWING_SNATCH, SimConfig(low_residual_speed=0.3), _identity),
    "parked_yaw_45_45_45": Scenario(_yaw_session(45, 45, 45), SimConfig(), _identity),
    "parked_yaw_70_70_70": Scenario(_yaw_session(70, 70, 70), SimConfig(), _identity),
    "parked_yaw_85_85_85": Scenario(_yaw_session(85, 85, 85), SimConfig(), _identity),
    "parked_yaw_120_120_120": Scenario(_yaw_session(120, 120, 120), SimConfig(), _identity),
    "parked_yaw_180_0_0": Scenario(_yaw_session(180, 0, 0), SimConfig(), _identity),
    "parked_yaw_0_120_0": Scenario(_yaw_session(0, 120, 0), SimConfig(), _identity),
    "physics": Scenario([Rest(3), Snatch(8, "L"), Hold(3), Rest(6), Swing(10), Rest(4)],
                        SimConfig(), _identity),
    "reconnect": Scenario([Rest(3), Swing(12), Rest(5), Swing(10), Rest(3)], SimConfig(),
                          _identity),
    "reconnect_short_rest": Scenario([Rest(3), Swing(12), Rest(1.5)], SimConfig(), _identity),
    "lockout_012": Scenario([Rest(3), Snatch(8, "R", lockout_s=0.12), Rest(3)], SimConfig(),
                            _identity),
    "lockout_008": Scenario([Rest(3), Snatch(8, "R", lockout_s=0.08), Rest(3)], SimConfig(),
                            _identity),
    "lockout_005": Scenario([Rest(3), Snatch(8, "R", lockout_s=0.05), Rest(3)], SimConfig(),
                            _identity),
    # test_pipeline's calibration sessions (the Kotlin test cuts calibration_late's gap)
    "calibration_after_set": Scenario([Rest(0.5), Swing(6), Rest(3), Swing(6), Rest(3)],
                                      SimConfig(), _identity),
    "short_swings": Scenario([Rest(3), Swing(2), Rest(3)], SimConfig(), _identity),
    "no_still_seed3": Scenario([Rest(0.5), Swing(5), Rest(1.0)], SimConfig(seed=3), _identity),
    "calibration_late": Scenario(CALIBRATION_LATE, SimConfig(), _identity),
    # unbridged gaps whose tilt is corrected backwards (before the calibration window) and from
    # the anchored segments (no static window follows the gap: its region runs to the end)
    "gap_before_calibration": Scenario(CALIBRATION_LATE, SimConfig(), _descent_gap(6, 160)),
    "gap_open_end": Scenario([Rest(3), Swing(12)], SimConfig(), _descent_gap(4, 160)),
    # test_live's simulator sessions that no scenario above covers (gaps are cut by the Kotlin
    # tests on the recorded run)
    "live_long": Scenario(LIVE_LONG, SimConfig(), _identity),
    "live_short": Scenario(LIVE_SHORT, SimConfig(), _identity),
    "live_short_seed2": Scenario(LIVE_SHORT, SimConfig(seed=2), _identity),
    "live_short_acc_bias": Scenario(LIVE_SHORT, SimConfig(acc_bias=(0.2, 0.3, 0.0)), _identity),
    "live_swing15": Scenario([Rest(3), Swing(15), Rest(4)], SimConfig(), _identity),
    # test_live's parked-turned bell, its case (0, 85, 0) (its own session, not _yaw_session's)
    "parked_yaw_0_85_0": Scenario([Rest(3, yaw_deg=0.0), Swing(6), Rest(5, yaw_deg=85.0),
                                   Snatch(5, "L"), Rest(3, yaw_deg=0.0)], SimConfig(), _identity),
    # Task 15: the last rep is put down from the top (no closing backswing)
    "put_down": Scenario([Rest(3), Snatch(6, "R", put_down=True), Rest(5)], SimConfig(),
                         _identity),
    "put_down_swing": Scenario([Rest(3), Swing(8, put_down=True), Rest(5)], SimConfig(), _identity),
    # a hold without tremor, long enough to outlive the window that held the snatch's low (live)
    "live_quiet_hold": Scenario([Rest(3), Snatch(3), Hold(8), Snatch(3), Rest(4)],
                                SimConfig(tremor_amp=0.0), _identity),
    "live_long_hold": Scenario([Rest(3), Snatch(3), Hold(60), Snatch(3), Rest(4)], SimConfig(),
                               _identity),
}
