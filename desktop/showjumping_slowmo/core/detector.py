"""Finds the horse in a video with an on-device object detector (MediaPipe EfficientDet-Lite0)."""
from __future__ import annotations

import math
import os
import sys
import urllib.request
from pathlib import Path
from typing import Callable

import cv2

from .jumps import HorseSample
from .video import VideoInfo

SAMPLE_FPS = 8.0
MODEL_NAME = "efficientdet_lite0.tflite"
MODEL_URL = (
    "https://storage.googleapis.com/mediapipe-models/object_detector/"
    "efficientdet_lite0/float32/1/efficientdet_lite0.tflite"
)


def _bundled_dirs() -> list[Path]:
    here = Path(__file__).resolve().parent.parent / "resources"
    dirs = [here]
    frozen = getattr(sys, "_MEIPASS", None)  # PyInstaller
    if frozen:
        dirs.insert(0, Path(frozen) / "showjumping_slowmo" / "resources")
    return dirs


def model_path() -> str:
    """The detector model: bundled with the app, otherwise downloaded once into the user's cache."""
    for d in _bundled_dirs():
        p = d / MODEL_NAME
        if p.is_file() and p.stat().st_size > 1_000_000:
            return str(p)
    cache = Path(os.environ.get("XDG_CACHE_HOME", Path.home() / ".cache")) / "showjumping-slowmo"
    target = cache / MODEL_NAME
    if not (target.is_file() and target.stat().st_size > 1_000_000):
        cache.mkdir(parents=True, exist_ok=True)
        tmp = target.with_suffix(".part")
        with urllib.request.urlopen(MODEL_URL, timeout=60) as r, open(tmp, "wb") as f:
            while chunk := r.read(1 << 16):
                f.write(chunk)
        tmp.replace(target)
    return str(target)


class Cancelled(Exception):
    pass


def track_horse(
    info: VideoInfo,
    progress: Callable[[float], None] = lambda p: None,
    cancelled: Callable[[], bool] = lambda: False,
) -> tuple[list[HorseSample], int]:
    """Returns (samples, frames analysed). One sample per sampled frame in which a horse was found."""
    import mediapipe as mp
    from mediapipe.tasks import python as mp_tasks
    from mediapipe.tasks.python import vision

    options = vision.ObjectDetectorOptions(
        base_options=mp_tasks.BaseOptions(model_asset_path=model_path()),
        running_mode=vision.RunningMode.IMAGE,
        score_threshold=0.25,
        max_results=10,
        category_allowlist=["horse"],
    )
    scale = min(1.0, 640.0 / max(info.width, info.height))
    w, h = max(16, round(info.width * scale)), max(16, round(info.height * scale))
    step = 1.0 / SAMPLE_FPS
    last = int(math.floor(info.duration / step))
    samples: list[HorseSample] = []
    analysed = 0

    cap = cv2.VideoCapture(info.path)
    detector = vision.ObjectDetector.create_from_options(options)
    try:
        pos = 0  # index of the next frame the capture will deliver
        for i in range(last + 1):
            if cancelled():
                raise Cancelled()
            target = min(info.frame_count - 1, int(round(i * step * info.fps)))
            while pos < target:
                if not cap.grab():
                    break
                pos += 1
            ok, frame = cap.read()
            if not ok or frame is None:
                break
            pos += 1
            analysed += 1
            small = cv2.resize(frame, (w, h), interpolation=cv2.INTER_AREA)
            rgb = cv2.cvtColor(small, cv2.COLOR_BGR2RGB)
            result = detector.detect(mp.Image(image_format=mp.ImageFormat.SRGB, data=rgb))
            if result.detections:
                best = max(result.detections, key=lambda d: d.bounding_box.width * d.bounding_box.height)
                box = best.bounding_box
                samples.append(HorseSample(i * step, (box.origin_y + box.height / 2) / h, box.height / h))
            progress(i / max(1, last))
    finally:
        detector.close()
        cap.release()
    return samples, analysed
