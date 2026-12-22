"""Reading video files: metadata, sequential frames."""
from __future__ import annotations

import hashlib
import os
from dataclasses import dataclass

import cv2


@dataclass(frozen=True)
class VideoInfo:
    path: str
    name: str
    width: int          # as displayed (rotation applied by OpenCV)
    height: int
    fps: float
    frame_count: int
    duration: float
    size_bytes: int

    @property
    def key(self) -> str:
        """Identifies the same video again: name, size, length and dimensions (not the folder)."""
        text = f"{self.name}|{self.size_bytes}|{int(self.duration * 1000)}|{self.width}x{self.height}"
        return hashlib.sha1(text.encode()).hexdigest()


def load_info(path: str) -> VideoInfo:
    cap = cv2.VideoCapture(path)
    try:
        if not cap.isOpened():
            raise ValueError("That file could not be opened as a video.")
        ok, frame = cap.read()
        if not ok or frame is None:
            raise ValueError("No video frames could be read from that file.")
        h, w = frame.shape[:2]
        fps = cap.get(cv2.CAP_PROP_FPS)
        if not fps or fps < 1 or fps > 480:
            fps = 30.0
        count = int(cap.get(cv2.CAP_PROP_FRAME_COUNT) or 0)
        if count <= 0:
            raise ValueError("The length of that video could not be determined.")
        return VideoInfo(
            path=path,
            name=os.path.basename(path),
            width=w,
            height=h,
            fps=float(fps),
            frame_count=count,
            duration=count / float(fps),
            size_bytes=os.path.getsize(path),
        )
    finally:
        cap.release()


class FrameReader:
    """Forward-only frame access by index. Keeps the last two frames so neighbouring pairs are cheap."""

    def __init__(self, path: str, frame_count: int):
        self.cap = cv2.VideoCapture(path)
        self.frame_count = frame_count
        self.pos = 0           # index of the next frame the capture will deliver
        self.cache: dict[int, object] = {}
        self.last = None

    def get(self, index: int):
        index = max(0, min(index, self.frame_count - 1))
        if index in self.cache:
            return self.cache[index]
        if index < self.pos:
            # Went backwards (should not happen on export): reopen at the start.
            self.cap.set(cv2.CAP_PROP_POS_FRAMES, index)
            self.pos = index
        while self.pos < index:
            if not self.cap.grab():
                break
            self.pos += 1
        ok, frame = self.cap.read()
        if ok and frame is not None:
            self.pos = index + 1
            self.last = frame
        else:
            frame = self.last
            self.pos = index + 1
        self.cache[index] = frame
        for k in [k for k in self.cache if k < index - 1]:
            del self.cache[k]
        return frame

    def close(self):
        self.cap.release()
