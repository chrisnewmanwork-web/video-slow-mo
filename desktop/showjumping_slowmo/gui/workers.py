from __future__ import annotations

from PySide6.QtCore import QThread, Signal

from ..core import detector, exporter
from ..core.curve import SpeedCurve
from ..core.exporter import ExportOptions
from ..core.video import VideoInfo


class AnalysisWorker(QThread):
    progress = Signal(float)
    done = Signal(object, int)     # samples, frames analysed
    failed = Signal(str)
    stopped = Signal()

    def __init__(self, info: VideoInfo):
        super().__init__()
        self.info = info
        self._cancel = False

    def cancel(self):
        self._cancel = True

    def run(self):
        try:
            samples, frames = detector.track_horse(self.info, self.progress.emit, lambda: self._cancel)
            self.done.emit(samples, frames)
        except detector.Cancelled:
            self.stopped.emit()
        except Exception as e:  # noqa: BLE001 - shown to the user
            self.failed.emit(f"{type(e).__name__}: {e}")


class ExportWorker(QThread):
    progress = Signal(float)
    done = Signal(str)
    failed = Signal(str)
    stopped = Signal()

    def __init__(self, info: VideoInfo, curve: SpeedCurve, out_path: str, opts: ExportOptions):
        super().__init__()
        self.info, self.curve, self.out_path, self.opts = info, curve, out_path, opts
        self._cancel = False

    def cancel(self):
        self._cancel = True

    def run(self):
        try:
            exporter.export(self.info, self.curve, self.out_path, self.opts, self.progress.emit, lambda: self._cancel)
            self.done.emit(self.out_path)
        except exporter.Cancelled:
            self.stopped.emit()
        except Exception as e:  # noqa: BLE001
            self.failed.emit(str(e))
