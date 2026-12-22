"""Dominant motions in a coarse flow field (port of the Android MotionModes)."""
from __future__ import annotations

import numpy as np


def _smooth(h: np.ndarray) -> np.ndarray:
    p = np.pad(h, ((0, 0), (1, 1)), mode="edge")
    h = (p[:, :-2] + 2 * p[:, 1:-1] + p[:, 2:]) / 4.0
    p = np.pad(h, ((1, 1), (0, 0)), mode="edge")
    return (p[:-2] + 2 * p[1:-1] + p[2:]) / 4.0


def dominant(flow_x, flow_y, bin_px: float, min_sep_px: float, max_modes: int, min_share: float = 0.03):
    """Up to `max_modes` (dx, dy) motions, strongest first. Near-zero and duplicate motions are dropped."""
    fx = np.asarray(flow_x, dtype=np.float64).ravel()
    fy = np.asarray(flow_y, dtype=np.float64).ravel()
    n = fx.size
    if n == 0 or fy.size != n or max_modes <= 0:
        return []
    lim = max(np.abs(fx).max(), np.abs(fy).max()) + bin_px
    bins = int(2 * lim / bin_px) + 1

    def bin_of(v):
        return np.clip(((v + lim) / (2 * lim) * bins).astype(int), 0, bins - 1)

    def centre(b):
        return -lim + (b + 0.5) * (2 * lim / bins)

    raw = np.zeros((bins, bins))
    np.add.at(raw, (bin_of(fx), bin_of(fy)), 1.0)
    hist = _smooth(raw)
    centres = centre(np.arange(bins))

    out, found = [], []
    for _ in range(max_modes + 2):
        if len(out) >= max_modes:
            break
        bi = int(np.argmax(hist))
        if hist.flat[bi] <= 0:
            break
        bx, by = divmod(bi, bins)
        cx, cy = centre(bx), centre(by)
        near = np.hypot(fx - cx, fy - cy) < bin_px * 1.5
        if not near.any():
            hist.flat[bi] = 0
            continue
        mx, my = float(fx[near].mean()), float(fy[near].mean())
        count = int(near.sum())
        gx, gy = np.meshgrid(centres, centres, indexing="ij")
        hist[np.hypot(gx - mx, gy - my) < min_sep_px] = 0
        near_zero = np.hypot(mx, my) < min_sep_px / 2
        duplicate = any(np.hypot(a - mx, b - my) < min_sep_px / 2 for a, b in found)
        found.append((mx, my))
        if count / n >= min_share and not near_zero and not duplicate:
            out.append((mx, my))
    return out
