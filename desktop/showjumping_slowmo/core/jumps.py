"""Turns the horse's position over time into suggested slow-motion moments (port of JumpAnalyzer)."""
from __future__ import annotations

import math
from dataclasses import dataclass
from enum import Enum

import numpy as np

from .curve import SpeedPoint

MAX_BRIDGED_GAP = 0.7
BASELINE_HALF_WINDOW = 1.5
MIN_JUMP = 0.25
MAX_JUMP = 3.0
JOIN_GAP = 0.3
PAD_BEFORE = 0.35
PAD_AFTER = 0.45


@dataclass(frozen=True)
class HorseSample:
    t: float
    center_y: float  # normalised to frame height, 0 = top
    height: float    # normalised to frame height


@dataclass(frozen=True)
class Moment:
    start: float
    end: float
    strength: float


class Sensitivity(Enum):
    HIGH = ("High", 0.10)
    MEDIUM = ("Medium", 0.16)
    LOW = ("Low", 0.24)

    @property
    def label(self) -> str:
        return self.value[0]

    @property
    def threshold(self) -> float:
        return self.value[1]


def _median(values) -> float:
    return float(np.median(np.asarray(values, dtype=float)))


def _regular_grid(samples, n, step, getter):
    out = [math.nan] * n
    srt = sorted(samples, key=lambda s: s.t)
    j = 0
    for i in range(n):
        t = i * step
        while j < len(srt) and srt[j].t < t - 1e-9:
            j += 1
        nxt = srt[j] if j < len(srt) else None
        prv = srt[j - 1] if j - 1 >= 0 else None
        if nxt is not None and abs(nxt.t - t) < 1e-6:
            out[i] = getter(nxt)
        elif prv is not None and nxt is not None and nxt.t - prv.t <= MAX_BRIDGED_GAP:
            f = (t - prv.t) / (nxt.t - prv.t)
            out[i] = getter(prv) + (getter(nxt) - getter(prv)) * f
    return out


def find_jumps(samples, duration, sample_step, sensitivity: Sensitivity) -> list[Moment]:
    if len(samples) < 5 or duration <= 0:
        return []
    step = sample_step
    n = int(math.floor(duration / step)) + 1
    cy = _regular_grid(samples, n, step, lambda s: s.center_y)
    hh = _regular_grid(samples, n, step, lambda s: s.height)
    valid_h = [h for h in hh if not math.isnan(h)]
    if len(valid_h) < 5:
        return []
    median_h = _median(valid_h)
    if median_h < 0.02:
        return []

    half = max(1, round(BASELINE_HALF_WINDOW / step))
    rise = [math.nan] * n
    for i in range(n):
        if math.isnan(cy[i]):
            continue
        window = [cy[j] for j in range(max(0, i - half), min(n - 1, i + half) + 1) if not math.isnan(cy[j])]
        if len(window) < 5:
            continue
        rise[i] = (_median(window) - cy[i]) / median_h

    smooth = [math.nan] * n
    for i in range(n):
        if math.isnan(rise[i]):
            continue
        vals = [rise[j] for j in range(max(0, i - 1), min(n - 1, i + 1) + 1) if not math.isnan(rise[j])]
        smooth[i] = sum(vals) / len(vals)

    thr = sensitivity.threshold
    runs: list[tuple[int, int]] = []
    i = 0
    while i < n:
        if not math.isnan(smooth[i]) and smooth[i] > thr:
            e = i
            while e + 1 < n and not math.isnan(smooth[e + 1]) and smooth[e + 1] > thr:
                e += 1
            runs.append((i, e))
            i = e + 1
        else:
            i += 1

    join_gap = math.ceil(JOIN_GAP / step)
    joined: list[tuple[int, int]] = []
    for a, b in runs:
        if joined and a - joined[-1][1] - 1 <= join_gap:
            joined[-1] = (joined[-1][0], b)
        else:
            joined.append((a, b))

    moments: list[Moment] = []
    for a, b in joined:
        length = (b - a + 1) * step
        if length < MIN_JUMP or length > MAX_JUMP:
            continue
        peak = max(smooth[k] for k in range(a, b + 1))
        moments.append(Moment(max(0.0, a * step - PAD_BEFORE), min(duration, (b + 1) * step + PAD_AFTER), peak / thr))

    merged: list[Moment] = []
    for m in moments:
        if merged and m.start <= merged[-1].end:
            last = merged[-1]
            merged[-1] = Moment(last.start, max(last.end, m.end), max(last.strength, m.strength))
        else:
            merged.append(m)
    return merged


def build_curve(moments, duration, slow_speed, ramp=0.3, base_speed=1.0) -> list[SpeedPoint]:
    """Points that play at `base_speed` except in the moments, which play at `slow_speed` with eased ramps."""
    raw = [SpeedPoint(0.0, base_speed)]
    groups: list[tuple[float, float]] = []
    for m in sorted(moments, key=lambda m: m.start):
        start = min(max(m.start, 0.0), duration)
        end = min(max(m.end, start), duration)
        if groups and start - ramp <= groups[-1][1] + ramp:
            groups[-1] = (groups[-1][0], max(groups[-1][1], end))
        else:
            groups.append((start, end))
    for start, end in groups:
        raw.append(SpeedPoint(max(0.0, start - ramp), base_speed))
        raw.append(SpeedPoint(start, slow_speed))
        raw.append(SpeedPoint(end, slow_speed))
        raw.append(SpeedPoint(min(duration, end + ramp), base_speed))
    raw.append(SpeedPoint(duration, base_speed))

    out: list[SpeedPoint] = []
    for p in raw:
        if out and p.t - out[-1].t < 0.02:
            out[-1] = SpeedPoint(out[-1].t, p.speed)
        else:
            out.append(p)
    out[0] = SpeedPoint(0.0, out[0].speed)
    out[-1] = SpeedPoint(duration, out[-1].speed)
    return out
