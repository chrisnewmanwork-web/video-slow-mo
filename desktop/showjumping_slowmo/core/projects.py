"""Settings saved for one particular video, stored as JSON files in the user's data folder."""
from __future__ import annotations

import json
import os
import time
from dataclasses import dataclass, field
from pathlib import Path

from .curve import SpeedPoint
from .jumps import HorseSample, Moment

MAX_PROJECTS = 50


@dataclass
class SavedProject:
    saved_at: float
    points: list[SpeedPoint]
    smooth: bool
    interpolation: str
    reduce_ghosting: bool
    output_fps: int
    suggested_speed: float
    sensitivity: str
    moments: list[Moment]
    disabled_moments: list[int]
    horse_samples: list[HorseSample] = field(default_factory=list)
    frames_analysed: int = -1   # -1 = the jump analysis was never run

    def to_json(self) -> str:
        return json.dumps(
            {
                "saved_at": self.saved_at,
                "points": [[p.t, p.speed] for p in self.points],
                "smooth": self.smooth,
                "interpolation": self.interpolation,
                "reduce_ghosting": self.reduce_ghosting,
                "output_fps": self.output_fps,
                "suggested_speed": self.suggested_speed,
                "sensitivity": self.sensitivity,
                "moments": [[m.start, m.end, m.strength] for m in self.moments],
                "disabled_moments": self.disabled_moments,
                "horse_samples": [[s.t, s.center_y, s.height] for s in self.horse_samples],
                "frames_analysed": self.frames_analysed,
            }
        )

    @staticmethod
    def from_json(text: str) -> "SavedProject | None":
        try:
            o = json.loads(text)
            return SavedProject(
                saved_at=float(o["saved_at"]),
                points=[SpeedPoint(float(t), float(s)) for t, s in o["points"]],
                smooth=bool(o["smooth"]),
                interpolation=str(o["interpolation"]),
                reduce_ghosting=bool(o["reduce_ghosting"]),
                output_fps=int(o["output_fps"]),
                suggested_speed=float(o["suggested_speed"]),
                sensitivity=str(o["sensitivity"]),
                moments=[Moment(float(a), float(b), float(c)) for a, b, c in o["moments"]],
                disabled_moments=[int(i) for i in o["disabled_moments"]],
                horse_samples=[HorseSample(float(a), float(b), float(c)) for a, b, c in o["horse_samples"]],
                frames_analysed=int(o["frames_analysed"]),
            )
        except Exception:
            return None


class ProjectStore:
    def __init__(self, folder: str | os.PathLike):
        self.folder = Path(folder)

    def _path(self, key: str) -> Path:
        return self.folder / f"{key}.json"

    def load(self, key: str) -> SavedProject | None:
        try:
            return SavedProject.from_json(self._path(key).read_text())
        except OSError:
            return None

    def save(self, key: str, project: SavedProject) -> None:
        self.folder.mkdir(parents=True, exist_ok=True)
        self._path(key).write_text(project.to_json())
        files = sorted(self.folder.glob("*.json"), key=lambda p: p.stat().st_mtime)
        for old in files[: max(0, len(files) - MAX_PROJECTS)]:
            old.unlink(missing_ok=True)

    def delete(self, key: str) -> None:
        self._path(key).unlink(missing_ok=True)


def now() -> float:
    return time.time()
