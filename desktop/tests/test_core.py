import math
import os
import subprocess
import sys

import numpy as np
import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

from showjumping_slowmo.core import audio, motion
from showjumping_slowmo.core.curve import SpeedCurve, SpeedPoint
from showjumping_slowmo.core.exporter import ExportOptions, export
from showjumping_slowmo.core.ffmpeg import ffmpeg_exe
from showjumping_slowmo.core.interpolate import build_pair_map, interpolate
from showjumping_slowmo.core.jumps import HorseSample, Sensitivity, build_curve, find_jumps
from showjumping_slowmo.core.video import load_info


def test_constant_curve():
    c = SpeedCurve.constant(10.0, 0.5)
    assert c.output_duration == pytest.approx(20.0, abs=1e-6)
    assert c.source_time_at(10.0) == pytest.approx(5.0, abs=1e-3)
    assert SpeedCurve.constant(10.0, 2.0).output_duration == pytest.approx(5.0, abs=1e-6)


def test_log_space_midpoint_is_one():
    c = SpeedCurve([SpeedPoint(0, 0.5), SpeedPoint(10, 2.0)], 10.0, smooth=False)
    assert c.speed_at(5.0) == pytest.approx(1.0, abs=1e-6)
    assert c.speed_at(-1) == pytest.approx(0.5)
    assert c.speed_at(11) == pytest.approx(2.0)


def test_round_trip_and_monotonic():
    c = SpeedCurve([SpeedPoint(0, 1), SpeedPoint(3, 0.25), SpeedPoint(4, 0.25), SpeedPoint(6, 3), SpeedPoint(10, 1)], 10.0)
    for s in np.linspace(0, 10, 41):
        assert c.source_time_at(c.output_time_at(s)) == pytest.approx(s, abs=2e-3)
    outs = [c.output_time_at(s) for s in np.linspace(0, 10, 200)]
    assert all(b >= a for a, b in zip(outs, outs[1:]))


def test_speed_is_clamped():
    c = SpeedCurve([SpeedPoint(0, 0.001), SpeedPoint(1, 100)], 1.0)
    assert 0.1 - 1e-9 <= c.speed_at(0) and c.speed_at(1) <= 8.0 + 1e-9


def _track(duration, jumps, step=0.125, base=0.6, height=0.25):
    out = []
    t = 0.0
    while t <= duration:
        cy = base
        for a, b in jumps:
            if a <= t <= b:
                cy = base - 0.5 * height * 1.6 * math.sin(math.pi * (t - a) / (b - a))
        out.append(HorseSample(round(t, 6), cy, height))
        t += step
    return out


def test_single_jump_found():
    m = find_jumps(_track(12, [(4.8, 6.4)]), 12.0, 0.125, Sensitivity.MEDIUM)
    assert len(m) == 1
    assert 4.0 < m[0].start < 5.0 and 6.0 < m[0].end < 7.2


def test_three_jumps_and_flat():
    m = find_jumps(_track(30, [(5, 6.5), (12, 13.5), (20, 21.4)]), 30.0, 0.125, Sensitivity.MEDIUM)
    assert len(m) == 3
    assert find_jumps(_track(12, []), 12.0, 0.125, Sensitivity.HIGH) == []


def test_sensitivity_changes_result():
    small = _track(12, [(5, 6.2)], height=0.25)
    small = [HorseSample(s.t, 0.6 - (0.6 - s.center_y) * 0.25, s.height) for s in small]
    assert find_jumps(small, 12.0, 0.125, Sensitivity.LOW) == []
    assert len(find_jumps(small, 12.0, 0.125, Sensitivity.HIGH)) >= 1


def test_build_curve_shape():
    from showjumping_slowmo.core.jumps import Moment

    pts = build_curve([Moment(4.0, 5.0, 1)], 10.0, 0.5)
    speeds = [(p.t, p.speed) for p in pts]
    assert speeds[0] == (0.0, 1.0) and speeds[-1] == (10.0, 1.0)
    assert (4.0, 0.5) in speeds and (5.0, 0.5) in speeds
    assert [p.t for p in pts] == sorted(p.t for p in pts)


def test_motion_modes():
    rng = np.random.default_rng(1)
    fx = np.concatenate([rng.normal(-40, 1, 600), rng.normal(0, 0.5, 300), rng.normal(-70, 1, 100)])
    fy = np.concatenate([rng.normal(0, 1, 600), rng.normal(0, 0.5, 300), rng.normal(2, 1, 100)])
    modes = motion.dominant(fx, fy, 6.0, 18.0, 2)
    assert len(modes) == 2
    assert modes[0][0] == pytest.approx(-40, abs=3)
    assert modes[1][0] == pytest.approx(-70, abs=3)


def test_audio_retime_length_and_pitch():
    sr = audio.RATE
    t = np.arange(sr * 2) / sr
    tone = (np.sin(2 * math.pi * 440 * t) * 10000).astype("<i2")
    stereo = np.stack([tone, tone], 1)
    out = audio.retime(stereo, SpeedCurve.constant(2.0, 0.5))
    assert len(out) == pytest.approx(sr * 4, abs=2)
    # Half speed -> the tone drops to 220 Hz: count zero crossings.
    sign = np.signbit(out[:, 0].astype(float))
    crossings = np.count_nonzero(sign[1:] != sign[:-1])
    assert crossings / 4.0 / 2 == pytest.approx(220, rel=0.03)


def test_pair_map_and_interpolation():
    import cv2

    rng = np.random.default_rng(0)
    base = (rng.random((270, 480, 3)) * 255).astype(np.uint8)
    base = cv2.normalize(cv2.GaussianBlur(base, (0, 0), 5), None, 0, 255, cv2.NORM_MINMAX)
    shifted = np.roll(base, -12, axis=1)
    pm = build_pair_map(base, shifted)
    assert any(abs(dx + 12) < 3 and abs(dy) < 3 for dx, dy in pm.layers[1:])
    mid = interpolate(base, shifted, 0.5, pm)
    assert mid.shape == base.shape and mid.dtype == np.uint8
    truth = np.roll(base, -6, axis=1)
    plain = interpolate(base, shifted, 0.5, None)
    inner = (slice(None), slice(40, -40))
    err_layered = np.abs(mid.astype(float) - truth)[inner].mean()
    err_plain = np.abs(plain.astype(float) - truth)[inner].mean()
    assert err_layered < err_plain * 0.6


@pytest.fixture(scope="module")
def sample_video(tmp_path_factory):
    path = str(tmp_path_factory.mktemp("v") / "in.mp4")
    subprocess.run(
        [ffmpeg_exe(), "-y", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=320x240:rate=30:duration=4",
         "-f", "lavfi", "-i", "sine=frequency=440:duration=4", "-c:v", "libx264", "-pix_fmt", "yuv420p",
         "-c:a", "aac", "-shortest", path],
        check=True,
    )
    return path


def _duration(path):
    import cv2

    cap = cv2.VideoCapture(path)
    n, fps = cap.get(cv2.CAP_PROP_FRAME_COUNT), cap.get(cv2.CAP_PROP_FPS)
    cap.release()
    return n / fps


def test_export_end_to_end(sample_video, tmp_path):
    info = load_info(sample_video)
    assert info.width == 320 and info.height == 240 and info.duration == pytest.approx(4.0, abs=0.1)
    curve = SpeedCurve([SpeedPoint(0, 1), SpeedPoint(1, 0.5), SpeedPoint(3, 0.5), SpeedPoint(4, 1)], info.duration)
    out = str(tmp_path / "out.mp4")
    seen = []
    export(info, curve, out, ExportOptions(), progress=seen.append)
    assert _duration(out) == pytest.approx(curve.output_duration, abs=0.1)
    assert seen[-1] == 1.0
    # Audio is kept and re-timed.
    probe = subprocess.run([ffmpeg_exe(), "-i", out], stderr=subprocess.PIPE, text=True).stderr
    assert "Audio: aac" in probe


def test_export_can_be_cancelled(sample_video, tmp_path):
    from showjumping_slowmo.core.exporter import Cancelled

    info = load_info(sample_video)
    with pytest.raises(Cancelled):
        export(info, SpeedCurve.constant(info.duration, 0.5), str(tmp_path / "x.mp4"), ExportOptions(), cancelled=lambda: True)
