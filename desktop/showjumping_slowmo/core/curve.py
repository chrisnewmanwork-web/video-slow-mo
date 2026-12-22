"""Speed curve: playback speed as a function of source time (port of the Android SpeedCurve)."""
from __future__ import annotations

import math
from dataclasses import dataclass

import numpy as np

MIN_SPEED = 0.1
MAX_SPEED = 8.0


@dataclass(frozen=True)
class SpeedPoint:
    t: float      # seconds into the SOURCE video
    speed: float  # playback speed (x) at that moment


class SpeedCurve:
    """Log-space interpolation between points (optionally eased), with the time mapping

        output_time(s) = integral from 0 to s of 1 / speed(u) du

    that the exporter uses to decide which source moment each output frame shows.
    """

    def __init__(self, points: list[SpeedPoint], duration: float, smooth: bool = True):
        if duration <= 0:
            raise ValueError("duration must be positive")
        if not points:
            raise ValueError("at least one control point is required")
        self.duration = float(duration)
        self.smooth = smooth
        self.points = sorted(
            (SpeedPoint(p.t, min(MAX_SPEED, max(MIN_SPEED, p.speed))) for p in points), key=lambda p: p.t
        )
        self._t = np.array([p.t for p in self.points])
        self._ls = np.log([p.speed for p in self.points])

        step = max(0.005, self.duration / 20000.0)
        n = math.ceil(self.duration / step)
        src = np.minimum(np.arange(n + 1) * step, self.duration)
        inv = 1.0 / self.speed_at_array(src)
        out = np.zeros(n + 1)
        out[1:] = np.cumsum((src[1:] - src[:-1]) * 0.5 * (inv[:-1] + inv[1:]))
        self._src = src
        self._out = out
        self.output_duration = float(out[-1])

    @staticmethod
    def constant(duration: float, speed: float = 1.0) -> "SpeedCurve":
        return SpeedCurve([SpeedPoint(0.0, speed), SpeedPoint(duration, speed)], duration)

    def speed_at_array(self, t: np.ndarray) -> np.ndarray:
        t = np.asarray(t, dtype=float)
        if len(self._t) == 1:
            return np.full(t.shape, math.exp(self._ls[0]))
        idx = np.clip(np.searchsorted(self._t, t, side="right"), 1, len(self._t) - 1)
        a_t, b_t = self._t[idx - 1], self._t[idx]
        span = b_t - a_t
        u = np.where(span > 1e-9, (t - a_t) / np.where(span > 1e-9, span, 1.0), 1.0)
        u = np.clip(u, 0.0, 1.0)
        if self.smooth:
            u = u * u * (3.0 - 2.0 * u)
        ls = self._ls[idx - 1] + (self._ls[idx] - self._ls[idx - 1]) * u
        ls = np.where(t <= self._t[0], self._ls[0], ls)
        ls = np.where(t >= self._t[-1], self._ls[-1], ls)
        return np.exp(ls)

    def speed_at(self, t: float) -> float:
        return float(self.speed_at_array(np.array([t]))[0])

    def output_time_at(self, source_sec: float) -> float:
        return float(np.interp(source_sec, self._src, self._out))

    def source_time_at_array(self, output_sec: np.ndarray) -> np.ndarray:
        return np.interp(output_sec, self._out, self._src)

    def source_time_at(self, output_sec: float) -> float:
        return float(np.interp(output_sec, self._out, self._src))
