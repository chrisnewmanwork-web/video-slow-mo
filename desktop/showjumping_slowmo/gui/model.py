"""Editor state and every edit operation, independent of any widget so it can be tested."""
from __future__ import annotations

import math
import time

from PySide6.QtCore import QObject, Signal

from ..core.curve import MAX_SPEED, MIN_SPEED, SpeedCurve, SpeedPoint
from ..core.jumps import Moment, Sensitivity, build_curve, find_jumps
from ..core.detector import SAMPLE_FPS
from ..core.projects import ProjectStore, SavedProject, now
from ..core.video import VideoInfo

MIN_GAP = 0.05
PRESETS = ["Normal", "Slow-mo 0.25x", "Time-lapse 4x", "Speed ramp", "Fast to slow", "Slow to fast"]


def snap(speed: float) -> float:
    """Clamp to the supported range and stick to exactly 1x when close, so 'normal' is easy to hit."""
    v = min(MAX_SPEED, max(MIN_SPEED, speed))
    return 1.0 if abs(math.log(v)) < 0.04 else v


class EditorModel(QObject):
    changed = Signal()

    def __init__(self, store: ProjectStore | None = None):
        super().__init__()
        self.store = store
        self.video: VideoInfo | None = None
        self.points: list[SpeedPoint] = []
        self.selected = -1
        self.smooth = True
        self.interpolation = "BLEND"
        self.reduce_ghosting = True
        self.output_fps = 0
        self.keep_audio = True
        self.sensitivity = Sensitivity.MEDIUM
        self.suggested_speed = 0.5
        self.moments: list[Moment] = []
        self.disabled: set[int] = set()
        self.analysis = "idle"          # idle | running | ready | failed
        self.analysis_message = ""
        self.horse_samples = []
        self.frames_analysed = 0
        self.saved: SavedProject | None = None
        self.offer_saved = False
        self._undo: list[list[SpeedPoint]] = []
        self._redo: list[list[SpeedPoint]] = []
        self._last_key: str | None = None
        self._last_time = 0.0

    # ---- derived ------------------------------------------------------------------------
    @property
    def curve(self) -> SpeedCurve | None:
        if self.video is None or not self.points:
            return None
        return SpeedCurve(self.points, self.video.duration, self.smooth)

    @property
    def can_undo(self) -> bool:
        return bool(self._undo)

    @property
    def can_redo(self) -> bool:
        return bool(self._redo)

    def _emit(self):
        self.changed.emit()

    # ---- loading --------------------------------------------------------------------------
    def load_video(self, info: VideoInfo):
        self.video = info
        self.points = [SpeedPoint(0.0, 1.0), SpeedPoint(info.duration, 1.0)]
        self.selected = -1
        self.moments, self.disabled = [], set()
        self.analysis, self.analysis_message = "idle", ""
        self.horse_samples, self.frames_analysed = [], 0
        self._undo.clear()
        self._redo.clear()
        self._last_key = None
        self.saved = self.store.load(info.key) if self.store else None
        self.offer_saved = self.saved is not None
        self._emit()

    # ---- curve editing --------------------------------------------------------------------
    def _commit(self, points: list[SpeedPoint], selected: int, key: str | None = None):
        t = time.monotonic()
        merge = key is not None and key == self._last_key and t - self._last_time < 0.6
        self._last_key, self._last_time = key, t
        if not merge and self.points:
            self._undo.append(self.points)
            del self._undo[:-100]
            self._redo.clear()
        self.points, self.selected = points, selected
        self._emit()

    def undo(self):
        if not self._undo:
            return
        self._redo.append(self.points)
        self.points, self.selected, self._last_key = self._undo.pop(), -1, None
        self._emit()

    def redo(self):
        if not self._redo:
            return
        self._undo.append(self.points)
        self.points, self.selected, self._last_key = self._redo.pop(), -1, None
        self._emit()

    def add_point(self, t: float, speed: float):
        if self.video is None:
            return
        d = self.video.duration
        tt = min(max(t, MIN_GAP), d - MIN_GAP)
        if any(abs(p.t - tt) < MIN_GAP for p in self.points):
            return
        updated = sorted(self.points + [SpeedPoint(tt, snap(speed))], key=lambda p: p.t)
        self._commit(updated, next(i for i, p in enumerate(updated) if p.t == tt))

    def select(self, index: int):
        self.selected = index
        self._emit()

    def move_point(self, index: int, t: float, speed: float):
        if self.video is None or not (0 <= index < len(self.points)):
            return
        d, last = self.video.duration, len(self.points) - 1
        if index == 0:
            tt = 0.0
        elif index == last:
            tt = d
        else:
            lo, hi = self.points[index - 1].t + MIN_GAP, self.points[index + 1].t - MIN_GAP
            tt = (self.points[index - 1].t + self.points[index + 1].t) / 2 if lo >= hi else min(max(t, lo), hi)
        updated = list(self.points)
        updated[index] = SpeedPoint(tt, snap(speed))
        if updated == self.points:
            if self.selected != index:
                self.selected = index
                self._emit()
            return
        self._commit(updated, index, f"move{index}")

    def set_selected_speed(self, speed: float):
        if 0 <= self.selected < len(self.points):
            p = self.points[self.selected]
            self.move_point(self.selected, p.t, speed)

    def delete_point(self, index: int):
        if 0 < index < len(self.points) - 1:
            self._commit([p for i, p in enumerate(self.points) if i != index], -1)

    def apply_preset(self, name: str):
        if self.video is None:
            return
        d = self.video.duration
        P = SpeedPoint
        table = {
            "Normal": [P(0, 1), P(d, 1)],
            "Slow-mo 0.25x": [P(0, 0.25), P(d, 0.25)],
            "Time-lapse 4x": [P(0, 4), P(d, 4)],
            "Speed ramp": [P(0, 1), P(d * 0.3, 1), P(d * 0.45, 0.2), P(d * 0.65, 0.2), P(d * 0.8, 1), P(d, 1)],
            "Fast to slow": [P(0, 4), P(d, 0.25)],
            "Slow to fast": [P(0, 0.25), P(d, 4)],
        }
        self._commit(table[name], -1)

    def slow_down_at(self, t: float):
        """Slow the video around `t` (the playhead) for a jump the detector missed."""
        if self.video is None:
            return
        d = self.video.duration
        centre = min(max(t, 0.0), d)
        built = build_curve([Moment(centre - 0.5, centre + 0.5, 1.0)], d, self.suggested_speed)
        fresh = [p for p in built if MIN_GAP <= p.t <= d - MIN_GAP]
        if not fresh:
            return
        lo, hi = fresh[0].t - MIN_GAP, fresh[-1].t + MIN_GAP
        n = len(self.points)
        kept = [p for i, p in enumerate(self.points) if i in (0, n - 1) or p.t < lo or p.t > hi]
        self._commit(sorted(kept + fresh, key=lambda p: p.t), -1)

    def set_smooth(self, v: bool):
        self.smooth = v
        self._emit()

    # ---- jump suggestions -----------------------------------------------------------------
    def detect_moments(self):
        if self.video is None:
            return []
        return find_jumps(self.horse_samples, self.video.duration, 1.0 / SAMPLE_FPS, self.sensitivity)

    def set_analysis_running(self):
        self.analysis, self.moments, self.disabled = "running", [], set()
        self._emit()

    def set_analysis_result(self, samples, frames: int):
        self.horse_samples, self.frames_analysed = samples, frames
        self.analysis = "ready"
        self.moments, self.disabled = self.detect_moments(), set()
        self._emit()

    def set_analysis_failed(self, message: str):
        self.analysis, self.analysis_message = "failed", message
        self._emit()

    def set_analysis_idle(self):
        self.analysis = "idle"
        self._emit()

    def set_sensitivity(self, s: Sensitivity):
        self.sensitivity = s
        if self.analysis == "ready":
            self.moments, self.disabled = self.detect_moments(), set()
        self._emit()

    def set_suggested_speed(self, v: float):
        self.suggested_speed = v
        self._emit()

    def toggle_moment(self, i: int):
        self.disabled ^= {i}
        self._emit()

    def apply_suggestions(self):
        if self.video is None:
            return
        enabled = [m for i, m in enumerate(self.moments) if i not in self.disabled]
        if enabled:
            self._commit(build_curve(enabled, self.video.duration, self.suggested_speed), -1)

    # ---- per-video saved settings -----------------------------------------------------------
    def save_project(self):
        if self.video is None or self.store is None:
            return
        ready = self.analysis == "ready"
        project = SavedProject(
            saved_at=now(), points=list(self.points), smooth=self.smooth, interpolation=self.interpolation,
            reduce_ghosting=self.reduce_ghosting, output_fps=self.output_fps,
            suggested_speed=self.suggested_speed, sensitivity=self.sensitivity.name,
            moments=list(self.moments), disabled_moments=sorted(self.disabled),
            horse_samples=list(self.horse_samples) if ready else [],
            frames_analysed=self.frames_analysed if ready else -1,
        )
        self.store.save(self.video.key, project)
        self.saved, self.offer_saved = project, False
        self._emit()

    def load_saved(self):
        s, v = self.saved, self.video
        if s is None or v is None:
            return
        d = v.duration
        valid = len(s.points) >= 2 and s.points[0].t <= 0.05 and abs(s.points[-1].t - d) <= 0.5
        if not valid:
            self.delete_saved()
            return
        self.horse_samples = list(s.horse_samples)
        self._commit([SpeedPoint(min(max(p.t, 0.0), d), min(MAX_SPEED, max(MIN_SPEED, p.speed))) for p in s.points], -1)
        self.smooth, self.interpolation = s.smooth, s.interpolation
        self.reduce_ghosting, self.output_fps = s.reduce_ghosting, s.output_fps
        self.suggested_speed = s.suggested_speed
        self.sensitivity = Sensitivity[s.sensitivity] if s.sensitivity in Sensitivity.__members__ else self.sensitivity
        self.moments = list(s.moments)
        self.disabled = {i for i in s.disabled_moments if 0 <= i < len(self.moments)}
        if s.frames_analysed >= 0:
            self.analysis, self.frames_analysed = "ready", s.frames_analysed
        else:
            self.analysis = "idle"
        self.offer_saved = False
        self._emit()

    def dismiss_offer(self):
        self.offer_saved = False
        self._emit()

    def delete_saved(self):
        if self.video is not None and self.store is not None:
            self.store.delete(self.video.key)
        self.saved, self.offer_saved = None, False
        self._emit()
