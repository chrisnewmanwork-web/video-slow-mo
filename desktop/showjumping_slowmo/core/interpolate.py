"""Blend interpolation with "Reduce ghosting" (CPU/OpenCV port of the Android shader pipeline).

Frames are cross-faded, but each area is faded along the motion that actually explains it
(camera pan vs. the horse that the camera follows vs. nearer fence posts), so the background
and fence do not double up. Layer motions come from a coarse 3-level block-matching flow whose
vectors are reduced to a few dominant motions; the choice of layer per area is computed once per
frame pair and shared by every in-between frame.
"""
from __future__ import annotations

import math
from dataclasses import dataclass

import cv2
import numpy as np

from . import motion

LEVELS = 3
RADII = (6, 3, 3)


@dataclass
class PairMap:
    layers: list[tuple[float, float]]   # (dx, dy) in full-resolution px, first is zero motion
    weights: np.ndarray                 # (K, gh, gw) float32, sums to 1 over K
    fallback: np.ndarray                # (gh, gw) 0..1, 1 = plain cross-fade


def _luma(img: np.ndarray) -> np.ndarray:
    return cv2.cvtColor(img, cv2.COLOR_BGR2GRAY).astype(np.float32) / 255.0


def _remap_shift(img: np.ndarray, sx, sy) -> np.ndarray:
    h, w = img.shape[:2]
    gx, gy = np.meshgrid(np.arange(w, dtype=np.float32), np.arange(h, dtype=np.float32))
    return cv2.remap(img, gx + sx, gy + sy, cv2.INTER_LINEAR, borderMode=cv2.BORDER_REPLICATE)


def _translate(img: np.ndarray, dx: float, dy: float) -> np.ndarray:
    """Content moves by (dx, dy): the result samples `img` at (x - dx, y - dy)."""
    h, w = img.shape[:2]
    m = np.array([[1, 0, dx], [0, 1, dy]], dtype=np.float32)
    return cv2.warpAffine(img, m, (w, h), flags=cv2.INTER_LINEAR, borderMode=cv2.BORDER_REPLICATE)


def _top_level(w: int, h: int) -> int:
    return max(LEVELS - 1, round(math.log2(max(w, h) / 480.0)) + LEVELS - 1)


def coarse_flow(a_bgr: np.ndarray, b_bgr: np.ndarray, top: int):
    """3-level symmetric block matching. Returns per-pixel flow (full-res px) at level top-2."""
    la, lb = _luma(a_bgr), _luma(b_bgr)
    pa, pb = [la], [lb]
    for _ in range(top):
        pa.append(cv2.pyrDown(pa[-1]))
        pb.append(cv2.pyrDown(pb[-1]))
    fx = fy = None
    for idx, radius in enumerate(RADII[:LEVELS]):
        lod = top - idx
        a, b = pa[lod], pb[lod]
        h, w = a.shape
        px = float(2 ** lod)
        if fx is None:
            fx = np.zeros((h, w), np.float32)
            fy = np.zeros((h, w), np.float32)
        else:
            fx = cv2.resize(fx, (w, h))
            fy = cv2.resize(fy, (w, h))
        best = np.full((h, w), 1e9, np.float32)
        bx, by = fx.copy(), fy.copy()
        for j in range(-radius, radius + 1):
            for i in range(-radius, radius + 1):
                dx = fx + i * px
                dy = fy + j * px
                wa = _remap_shift(a, -0.5 * dx / px, -0.5 * dy / px)
                wb = _remap_shift(b, 0.5 * dx / px, 0.5 * dy / px)
                cost = cv2.boxFilter(np.abs(wa - wb), -1, (5, 5)) + 0.002 * math.hypot(i, j)
                m = cost < best
                best = np.where(m, cost, best)
                bx = np.where(m, dx, bx)
                by = np.where(m, dy, by)
        fx, fy = bx, by
    return fx, fy


def build_pair_map(a_bgr, b_bgr, tau=0.02, fb=(0.05, 0.14), grid_div=8) -> PairMap:
    h, w = a_bgr.shape[:2]
    top = _top_level(w, h)
    fx, fy = coarse_flow(a_bgr, b_bgr, top)
    cands = motion.dominant(fx, fy, bin_px=6.0, min_sep_px=18.0, max_modes=2)
    layers = [(0.0, 0.0)] + [(float(dx), float(dy)) for dx, dy in cands]

    gh, gw = max(1, h // grid_div), max(1, w // grid_div)
    la, lb = cv2.pyrDown(_luma(a_bgr)), cv2.pyrDown(_luma(b_bgr))   # level 1
    errs = []
    for dx, dy in layers:
        wa = _translate(la, 0.5 * dx / 2, 0.5 * dy / 2)
        wb = _translate(lb, -0.5 * dx / 2, -0.5 * dy / 2)
        e = cv2.boxFilter(np.abs(wa - wb), -1, (9, 9))
        errs.append(cv2.resize(e, (gw, gh), interpolation=cv2.INTER_LINEAR))
    e = np.stack(errs, 0)
    emin = e.min(0, keepdims=True)
    wts = np.exp(-(e - emin) / tau)
    wts /= wts.sum(0, keepdims=True)
    m = np.clip((e.min(0) - fb[0]) / (fb[1] - fb[0]), 0, 1)
    m = m * m * (3 - 2 * m)
    return PairMap(layers, np.round(wts * 255) / 255, np.round(m * 255) / 255)


def interpolate(a_bgr: np.ndarray, b_bgr: np.ndarray, alpha: float, pm: PairMap | None) -> np.ndarray:
    """Frame at fraction `alpha` between A and B. With pm=None this is a plain cross-fade."""
    if alpha <= 0.0:
        return a_bgr
    if alpha >= 1.0:
        return b_bgr
    a = a_bgr.astype(np.float32)
    b = b_bgr.astype(np.float32)
    blend = cv2.addWeighted(a, 1 - alpha, b, alpha, 0)
    if pm is None:
        return np.clip(blend, 0, 255).astype(np.uint8)
    h, w = a.shape[:2]

    def up(x):
        return cv2.resize(x.astype(np.float32), (w, h), interpolation=cv2.INTER_LINEAR)[..., None]

    out = np.zeros_like(a)
    for k, (dx, dy) in enumerate(pm.layers):
        if dx == 0.0 and dy == 0.0:
            layer = blend
        else:
            wa = _translate(a, alpha * dx, alpha * dy)
            wb = _translate(b, -(1 - alpha) * dx, -(1 - alpha) * dy)
            layer = cv2.addWeighted(wa, 1 - alpha, wb, alpha, 0)
        out += up(pm.weights[k]) * layer
    m = up(pm.fallback)
    out = out * (1 - m) + blend * m
    return np.clip(out, 0, 255).astype(np.uint8)
