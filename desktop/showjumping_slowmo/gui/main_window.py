from __future__ import annotations

import os
from pathlib import Path

import cv2
from PySide6.QtCore import QSettings, QStandardPaths, Qt, QTimer, QUrl
from PySide6.QtGui import QDesktopServices, QImage, QKeySequence, QPixmap, QShortcut
from PySide6.QtMultimedia import QAudioOutput, QMediaPlayer
from PySide6.QtMultimediaWidgets import QVideoWidget
from PySide6.QtWidgets import (
    QButtonGroup, QCheckBox, QComboBox, QDoubleSpinBox, QFileDialog, QFrame, QGroupBox, QHBoxLayout, QLabel, QMainWindow,
    QMessageBox, QProgressBar, QPushButton, QRadioButton, QScrollArea, QSlider, QSplitter, QVBoxLayout, QWidget,
)

from ..core import video as video_mod
from ..core.exporter import ExportOptions
from ..core.jumps import Sensitivity
from ..core.projects import ProjectStore
from .curve_editor import CurveEditor, fmt_time
from .model import PRESETS, EditorModel
from .workers import AnalysisWorker, ExportWorker

APP_TITLE = "Showjumping Slow-Mo"
PRIVACY_URL = "https://github.com/chrisnewmanwork-web/video-slow-mo/blob/main/PRIVACY.md"
TIPS = (
    "<b>Quick tips</b><ol>"
    "<li>Open a video, then press <b>Find jumps</b> to slow the jumps down automatically.</li>"
    "<li>On the speed curve: click to add a point, drag a point to change its time and speed, "
    "double-click a point to delete it, mouse wheel to zoom, right-drag to pan.</li>"
    "<li><b>0.5x</b> is the slow-down speed that gives the most professional look.</li>"
    "<li>Export with <b>Blend</b> and <b>Reduce ghosting</b> on, especially for video shot outdoors.</li>"
    "<li>Your choices are remembered. Use <b>Save settings</b> to keep the curve for a particular video.</li>"
    "</ol>Everything runs on your computer. Nothing is uploaded."
)


def card(title: str) -> tuple[QGroupBox, QVBoxLayout]:
    box = QGroupBox(title)
    lay = QVBoxLayout(box)
    lay.setSpacing(8)
    return box, lay


def hint(text: str) -> QLabel:
    lab = QLabel(text)
    lab.setWordWrap(True)
    f = lab.font()
    f.setPointSizeF(max(7.5, f.pointSizeF() - 1))
    lab.setFont(f)
    lab.setEnabled(False)   # greyed text, theme-aware
    return lab


class ClickableLabel(QLabel):
    def __init__(self, on_click):
        super().__init__()
        self._on_click = on_click
        self.setCursor(Qt.PointingHandCursor)

    def mousePressEvent(self, e):
        self._on_click()


class MainWindow(QMainWindow):
    def __init__(self, data_dir: str | None = None):
        super().__init__()
        self.setWindowTitle(APP_TITLE)
        self.resize(1280, 820)
        self.setAcceptDrops(True)
        self.settings = QSettings("showjumping-slowmo", "app")
        folder = data_dir or os.path.join(
            QStandardPaths.writableLocation(QStandardPaths.AppDataLocation) or str(Path.home() / ".local/share"),
            "projects",
        )
        self.model = EditorModel(ProjectStore(folder))
        self._load_options()
        self.analysis_worker: AnalysisWorker | None = None
        self.export_worker: ExportWorker | None = None
        self.preview_end: float | None = None
        self._busy_rate = False

        # ---- player ---------------------------------------------------------------------
        self.player = QMediaPlayer(self)
        self.audio = QAudioOutput(self)
        self.player.setAudioOutput(self.audio)
        self.video_widget = QVideoWidget()
        self.video_widget.setMinimumSize(320, 180)
        self.player.setVideoOutput(self.video_widget)
        self.player.positionChanged.connect(self._on_position)
        self.player.playbackStateChanged.connect(self._sync_play_button)

        self.play_btn = QPushButton("Play")
        self.play_btn.clicked.connect(self._toggle_play)
        self.slider = QSlider(Qt.Horizontal)
        self.slider.setRange(0, 10000)
        self.slider.sliderMoved.connect(self._slider_moved)
        self.time_label = QLabel("0:00.0 / 0:00.0")
        self.speed_label = QLabel("1.00x")
        self.open_btn = QPushButton("Open video…")
        self.open_btn.clicked.connect(self.open_dialog)
        tips_btn = QPushButton("Tips")
        tips_btn.clicked.connect(self.show_tips)

        top = QHBoxLayout()
        self.title_label = QLabel(f"<b>{APP_TITLE}</b>")
        top.addWidget(self.title_label)
        top.addStretch(1)
        top.addWidget(tips_btn)
        top.addWidget(self.open_btn)

        transport = QHBoxLayout()
        transport.addWidget(self.play_btn)
        transport.addWidget(self.slider, 1)
        transport.addWidget(self.time_label)
        transport.addWidget(QLabel("Speed:"))
        transport.addWidget(self.speed_label)

        self.curve_editor = CurveEditor(self.model)
        self.curve_editor.seek.connect(self.seek)

        self.empty_label = QLabel(
            "<h2>Re-time any video</h2>Open a video (or drop one here), then draw a speed curve or let the app "
            "find the jumps. Slow sections get extra frames so they stay smooth."
        )
        self.empty_label.setAlignment(Qt.AlignCenter)
        self.empty_label.setWordWrap(True)

        left = QWidget()
        ll = QVBoxLayout(left)
        ll.addLayout(top)
        ll.addWidget(self.video_widget, 3)
        ll.addWidget(self.empty_label, 3)
        ll.addLayout(transport)
        ll.addWidget(self.curve_editor, 2)

        # ---- side panel -----------------------------------------------------------------
        side = QWidget()
        sl = QVBoxLayout(side)
        sl.setSpacing(10)
        sl.addWidget(self._build_saved_card())
        sl.addWidget(self._build_curve_card())
        sl.addWidget(self._build_jump_card())
        sl.addWidget(self._build_export_card())
        sl.addStretch(1)
        scroll = QScrollArea()
        scroll.setWidgetResizable(True)
        scroll.setWidget(side)
        scroll.setFrameShape(QFrame.NoFrame)
        scroll.setMinimumWidth(380)

        split = QSplitter()
        split.addWidget(left)
        split.addWidget(scroll)
        split.setStretchFactor(0, 3)
        split.setStretchFactor(1, 2)
        self.setCentralWidget(split)

        QShortcut(QKeySequence.Undo, self, activated=self.model.undo)
        QShortcut(QKeySequence("Ctrl+Y"), self, activated=self.model.redo)
        QShortcut(QKeySequence("Ctrl+Shift+Z"), self, activated=self.model.redo)
        QShortcut(QKeySequence("Ctrl+O"), self, activated=self.open_dialog)
        QShortcut(QKeySequence(Qt.Key_Space), self, activated=self._toggle_play)

        self.model.changed.connect(self.refresh)
        self.refresh()
        if not self.settings.value("tips_seen", False, type=bool):
            QTimer.singleShot(300, self._first_run_tips)

    # ---- settings -------------------------------------------------------------------------
    def _load_options(self):
        s, m = self.settings, self.model
        m.smooth = s.value("smooth", True, type=bool)
        m.interpolation = s.value("interpolation", "BLEND", type=str)
        m.reduce_ghosting = s.value("reduce_ghosting", True, type=bool)
        m.output_fps = s.value("output_fps", 0, type=int)
        m.keep_audio = s.value("keep_audio", True, type=bool)
        m.suggested_speed = s.value("suggested_speed", 0.5, type=float)
        name = s.value("sensitivity", "MEDIUM", type=str)
        m.sensitivity = Sensitivity[name] if name in Sensitivity.__members__ else Sensitivity.MEDIUM

    def _save_options(self):
        s, m = self.settings, self.model
        s.setValue("smooth", m.smooth)
        s.setValue("interpolation", m.interpolation)
        s.setValue("reduce_ghosting", m.reduce_ghosting)
        s.setValue("output_fps", m.output_fps)
        s.setValue("keep_audio", m.keep_audio)
        s.setValue("suggested_speed", m.suggested_speed)
        s.setValue("sensitivity", m.sensitivity.name)

    def _first_run_tips(self):
        if self.settings.value("tips_seen", False, type=bool):
            return
        self.settings.setValue("tips_seen", True)
        self.show_tips()

    def show_tips(self):
        box = QMessageBox(self)
        box.setWindowTitle("Quick tips")
        box.setTextFormat(Qt.RichText)
        box.setText(TIPS)
        priv = box.addButton("Privacy policy", QMessageBox.ActionRole)
        box.addButton("Got it", QMessageBox.AcceptRole)
        box.exec()
        if box.clickedButton() is priv:
            QDesktopServices.openUrl(QUrl(PRIVACY_URL))

    # ---- cards ----------------------------------------------------------------------------
    def _build_saved_card(self):
        self.saved_box, lay = card("Settings for this video")
        self.saved_text = QLabel()
        self.saved_text.setWordWrap(True)
        row = QHBoxLayout()
        self.save_btn = QPushButton("Save settings")
        self.save_btn.clicked.connect(self.model.save_project)
        self.load_btn = QPushButton("Load saved")
        self.load_btn.clicked.connect(self.model.load_saved)
        self.not_now_btn = QPushButton("Not now")
        self.not_now_btn.clicked.connect(self.model.dismiss_offer)
        self.forget_btn = QPushButton("Forget")
        self.forget_btn.clicked.connect(self.model.delete_saved)
        for b in (self.save_btn, self.load_btn, self.not_now_btn, self.forget_btn):
            row.addWidget(b)
        lay.addWidget(self.saved_text)
        lay.addLayout(row)
        return self.saved_box

    def _build_curve_card(self):
        box, lay = card("Speed curve")
        row = QHBoxLayout()
        self.preset_box = QComboBox()
        self.preset_box.addItem("Preset…")
        self.preset_box.addItems(PRESETS)
        self.preset_box.activated.connect(lambda i: i > 0 and self.model.apply_preset(PRESETS[i - 1]))
        self.undo_btn = QPushButton("Undo")
        self.undo_btn.clicked.connect(self.model.undo)
        self.redo_btn = QPushButton("Redo")
        self.redo_btn.clicked.connect(self.model.redo)
        fit_btn = QPushButton("Fit")
        fit_btn.setToolTip("Zoom the graph out to show the whole video")
        fit_btn.clicked.connect(self.curve_editor.fit)
        for w in (self.preset_box, self.undo_btn, self.redo_btn, fit_btn):
            row.addWidget(w)
        lay.addLayout(row)

        self.slow_here_btn = QPushButton()
        self.slow_here_btn.clicked.connect(lambda: self.model.slow_down_at(self.playhead))
        lay.addWidget(self.slow_here_btn)
        lay.addWidget(hint("Missed a jump? Move the playhead to it and press this to add a slow-down around that moment."))

        sel = QHBoxLayout()
        self.sel_label = QLabel("Selected point:")
        self.sel_speed = QDoubleSpinBox()
        self.sel_speed.setRange(0.1, 8.0)
        self.sel_speed.setDecimals(2)
        self.sel_speed.setSingleStep(0.05)
        self.sel_speed.setSuffix("x")
        self.sel_speed.editingFinished.connect(lambda: self.model.set_selected_speed(self.sel_speed.value()))
        self.del_btn = QPushButton("Delete point")
        self.del_btn.clicked.connect(lambda: self.model.delete_point(self.model.selected))
        sel.addWidget(self.sel_label)
        sel.addWidget(self.sel_speed)
        sel.addWidget(self.del_btn)
        lay.addLayout(sel)

        self.smooth_check = QCheckBox("Smooth curve")
        self.smooth_check.toggled.connect(self._smooth_toggled)
        lay.addWidget(self.smooth_check)
        return box

    def _build_jump_card(self):
        box, lay = card("Auto slow-down for jumps")
        lay.addWidget(hint(
            "Finds the horse in the video and suggests slow motion for the moments it is jumping. Works best "
            "when the camera follows the horse. Runs on your computer and can take a while on long clips."
        ))
        self.find_btn = QPushButton("Find jumps")
        self.find_btn.clicked.connect(self.find_jumps)
        self.analysis_bar = QProgressBar()
        self.analysis_bar.setRange(0, 1000)
        self.cancel_analysis_btn = QPushButton("Cancel")
        self.cancel_analysis_btn.clicked.connect(lambda: self.analysis_worker and self.analysis_worker.cancel())
        self.analysis_label = QLabel()
        self.analysis_label.setWordWrap(True)
        lay.addWidget(self.find_btn)
        lay.addWidget(self.analysis_bar)
        lay.addWidget(self.cancel_analysis_btn)
        lay.addWidget(self.analysis_label)

        self.jump_options = QWidget()
        jl = QVBoxLayout(self.jump_options)
        jl.setContentsMargins(0, 0, 0, 0)
        jl.addWidget(QLabel("Sensitivity"))
        self.sens_group = QButtonGroup(self)
        self.sens_buttons = {}
        r1 = QHBoxLayout()
        for s_ in Sensitivity:
            rb = QRadioButton(s_.label)
            self.sens_group.addButton(rb)
            self.sens_buttons[s_] = rb
            rb.clicked.connect(lambda _c=False, v=s_: self.model.set_sensitivity(v))
            r1.addWidget(rb)
        r1.addStretch(1)
        jl.addLayout(r1)
        jl.addWidget(QLabel("Slow-down speed"))
        self.speed_group = QButtonGroup(self)
        self.speed_buttons = {}
        r2 = QHBoxLayout()
        for label, v in (("0.5x (recommended)", 0.5), ("0.25x", 0.25), ("0.15x", 0.15)):
            rb = QRadioButton(label)
            self.speed_group.addButton(rb)
            self.speed_buttons[v] = rb
            rb.clicked.connect(lambda _c=False, val=v: self.model.set_suggested_speed(val))
            r2.addWidget(rb)
        r2.addStretch(1)
        jl.addLayout(r2)
        jl.addWidget(hint("Recommended: 0.5x gives a much more professional-looking result."))
        jl.addWidget(hint(
            "Click a picture to play that jump and check it, then untick any that aren't jumps. "
            "Shaded areas on the graph show the suggested moments."
        ))
        self.moments_layout = QVBoxLayout()
        jl.addLayout(self.moments_layout)
        self.apply_btn = QPushButton("Apply to curve")
        self.apply_btn.clicked.connect(self.model.apply_suggestions)
        jl.addWidget(self.apply_btn)
        lay.addWidget(self.jump_options)
        return box

    def _build_export_card(self):
        box, lay = card("Export")
        lay.addWidget(QLabel("Extra frames for slow sections"))
        self.interp_box = QComboBox()
        self.interp_box.addItem("Off", "NONE")
        self.interp_box.addItem("Blend", "BLEND")
        self.interp_box.activated.connect(self._interp_changed)
        lay.addWidget(self.interp_box)
        self.ghost_check = QCheckBox("Reduce ghosting")
        self.ghost_check.toggled.connect(self._ghost_toggled)
        lay.addWidget(self.ghost_check)
        self.ghost_hint = hint(
            "Lines the cross-fade up with the camera pan so the background and fence don't double up. "
            "Slower to export. Recommended for video shot outdoors, where it works best."
        )
        lay.addWidget(self.ghost_hint)
        r = QHBoxLayout()
        r.addWidget(QLabel("Frame rate"))
        self.fps_box = QComboBox()
        for label, v in (("Same as video", 0), ("30", 30), ("60", 60)):
            self.fps_box.addItem(label, v)
        self.fps_box.activated.connect(self._fps_changed)
        r.addWidget(self.fps_box, 1)
        lay.addLayout(r)
        self.audio_check = QCheckBox("Keep the sound (pitch follows the speed)")
        self.audio_check.toggled.connect(self._audio_toggled)
        lay.addWidget(self.audio_check)
        self.result_label = QLabel()
        self.result_label.setWordWrap(True)
        lay.addWidget(self.result_label)
        self.export_btn = QPushButton("Export video…")
        self.export_btn.clicked.connect(self.export)
        self.export_bar = QProgressBar()
        self.export_bar.setRange(0, 1000)
        self.cancel_export_btn = QPushButton("Cancel export")
        self.cancel_export_btn.clicked.connect(lambda: self.export_worker and self.export_worker.cancel())
        self.export_status = QLabel()
        self.export_status.setWordWrap(True)
        self.export_status.setOpenExternalLinks(False)
        self.show_btn = QPushButton("Show in folder")
        self.show_btn.clicked.connect(self._show_export)
        for w in (self.export_btn, self.export_bar, self.cancel_export_btn, self.export_status, self.show_btn):
            lay.addWidget(w)
        self._last_export = ""
        return box

    # ---- option handlers --------------------------------------------------------------------
    def _smooth_toggled(self, v):
        if v != self.model.smooth:
            self.model.set_smooth(v)

    def _interp_changed(self, i):
        self.model.interpolation = self.interp_box.itemData(i)
        self.model.changed.emit()

    def _ghost_toggled(self, v):
        if v != self.model.reduce_ghosting:
            self.model.reduce_ghosting = v
            self.model.changed.emit()

    def _fps_changed(self, i):
        self.model.output_fps = self.fps_box.itemData(i)
        self.model.changed.emit()

    def _audio_toggled(self, v):
        if v != self.model.keep_audio:
            self.model.keep_audio = v
            self.model.changed.emit()

    # ---- opening videos -----------------------------------------------------------------------
    def open_dialog(self):
        start = self.settings.value("last_dir", str(Path.home() / "Videos"), type=str)
        path, _ = QFileDialog.getOpenFileName(
            self, "Open video", start, "Video files (*.mp4 *.mov *.m4v *.mkv *.avi *.webm *.mts);;All files (*)"
        )
        if path:
            self.open_path(path)

    def open_path(self, path: str):
        try:
            info = video_mod.load_info(path)
        except Exception as e:  # noqa: BLE001
            QMessageBox.warning(self, "Couldn't open video", str(e))
            return
        if self.analysis_worker:
            self.analysis_worker.cancel()
        self.settings.setValue("last_dir", os.path.dirname(path))
        self.player.setSource(QUrl.fromLocalFile(path))
        self.preview_end = None
        self.playhead = 0.0
        self.model.load_video(info)
        self.player.pause()

    def dragEnterEvent(self, e):
        if e.mimeData().hasUrls():
            e.acceptProposedAction()

    def dropEvent(self, e):
        urls = e.mimeData().urls()
        if urls:
            self.open_path(urls[0].toLocalFile())

    # ---- playback ---------------------------------------------------------------------------
    playhead = 0.0

    def _toggle_play(self):
        if self.model.video is None:
            return
        self.preview_end = None
        if self.player.playbackState() == QMediaPlayer.PlayingState:
            self.player.pause()
        else:
            self.player.play()

    def _sync_play_button(self, *_):
        self.play_btn.setText("Pause" if self.player.playbackState() == QMediaPlayer.PlayingState else "Play")

    def seek(self, t: float):
        self.preview_end = None
        self.playhead = t
        self.player.setPosition(int(t * 1000))
        self._update_time()

    def _slider_moved(self, v):
        if self.model.video:
            self.seek(v / 10000.0 * self.model.video.duration)

    def _on_position(self, ms: int):
        self.playhead = ms / 1000.0
        curve = self.model.curve
        if curve is not None:
            rate = curve.speed_at(self.playhead)
            if abs(rate - self.player.playbackRate()) > 0.01:
                self.player.setPlaybackRate(rate)
            self.speed_label.setText(f"{rate:.2f}x")
        if self.preview_end is not None and self.playhead >= self.preview_end:
            self.player.pause()
            self.preview_end = None
        self._update_time()

    def _update_time(self):
        v = self.model.video
        if not v:
            return
        self.time_label.setText(f"{fmt_time(self.playhead)} / {fmt_time(v.duration)}")
        self.slider.blockSignals(True)
        self.slider.setValue(int(self.playhead / v.duration * 10000))
        self.slider.blockSignals(False)
        self.curve_editor.playhead = self.playhead
        self.curve_editor.update()
        self.slow_here_btn.setText(
            f"Slow down here ({self.model.suggested_speed:g}x) at {fmt_time(self.playhead)}"
        )

    def play_range(self, start: float, end: float):
        self.player.setPosition(int(start * 1000))
        self.playhead = start
        self.preview_end = end
        self.curve_editor.show_time(start)
        self.player.play()

    # ---- jump analysis --------------------------------------------------------------------
    def find_jumps(self):
        if self.model.video is None or self.analysis_worker is not None:
            return
        self.model.set_analysis_running()
        w = AnalysisWorker(self.model.video)
        self.analysis_worker = w
        w.progress.connect(self._analysis_progress)
        w.done.connect(self._analysis_done)
        w.failed.connect(self._analysis_failed)
        w.stopped.connect(self._analysis_stopped)
        w.finished.connect(self._analysis_finished)
        w.start()

    def _analysis_progress(self, p):
        self.analysis_bar.setValue(int(p * 1000))

    def _analysis_finished(self):
        self.analysis_worker = None

    def _analysis_done(self, samples, frames):
        self.model.set_analysis_result(samples, frames)

    def _analysis_failed(self, msg):
        self.model.set_analysis_failed(msg)

    def _analysis_stopped(self):
        self.model.set_analysis_idle()

    # ---- export ---------------------------------------------------------------------------
    def export(self):
        v, curve = self.model.video, self.model.curve
        if v is None or curve is None or self.export_worker is not None:
            return
        default = str(Path(self.settings.value("export_dir", str(Path.home() / "Videos"), type=str))
                      / f"{Path(v.name).stem}-slowmo.mp4")
        path, _ = QFileDialog.getSaveFileName(self, "Export video", default, "MP4 video (*.mp4)")
        if not path:
            return
        if not path.lower().endswith(".mp4"):
            path += ".mp4"
        self.settings.setValue("export_dir", os.path.dirname(path))
        opts = ExportOptions(
            interpolation=self.model.interpolation, reduce_ghosting=self.model.reduce_ghosting,
            output_fps=self.model.output_fps, keep_audio=self.model.keep_audio,
        )
        w = ExportWorker(v, curve, path, opts)
        self.export_worker = w
        self._last_export = path
        self.export_status.setText("Exporting…")
        # Connect to methods of this window (not lambdas) so the slots run on the GUI thread.
        w.progress.connect(self._export_progress)
        w.done.connect(self._export_done)
        w.failed.connect(self._export_failed)
        w.stopped.connect(self._export_stopped)
        w.finished.connect(self._export_finished)
        self.refresh()
        w.start()

    def _export_progress(self, p):
        self.export_bar.setValue(int(p * 1000))
        self.export_status.setText(f"Exporting… {int(p * 100)}%")

    def _export_done(self, path):
        self.export_status.setText(f"Saved to {path}")

    def _export_failed(self, message):
        self.export_status.setText(f"Export failed: {message}")

    def _export_stopped(self):
        self.export_status.setText("Export cancelled.")

    def _export_finished(self):
        self.export_worker = None
        self.refresh()

    def _show_export(self):
        if self._last_export:
            QDesktopServices.openUrl(QUrl.fromLocalFile(os.path.dirname(self._last_export)))

    # ---- refresh ----------------------------------------------------------------------------
    def refresh(self):
        m = self.model
        self._save_options()
        has = m.video is not None
        exporting = self.export_worker is not None
        self.video_widget.setVisible(has)
        self.empty_label.setVisible(not has)
        self.title_label.setText(f"<b>{APP_TITLE}</b>" + (f"  ·  {m.video.name}" if has else ""))
        for w in (self.slider, self.play_btn, self.curve_editor):
            w.setEnabled(has)

        # saved settings
        s = m.saved
        self.saved_box.setEnabled(has)
        import datetime as _dt
        when = _dt.datetime.fromtimestamp(s.saved_at).strftime("%d %b %Y %H:%M") if s else ""
        if m.offer_saved and s:
            self.saved_text.setText(f"<b>Saved settings found.</b> You saved settings for this video on {when}: "
                                    "the speed curve, export options and jump suggestions. Load them?")
            self.load_btn.setText("Load saved settings")
        else:
            self.saved_text.setText(f"Last saved {when}. Saving again replaces it." if s else
                                    "Save your speed curve, export options and jump suggestions so you can reload "
                                    "them next time you open this video.")
            self.load_btn.setText("Load saved")
        self.save_btn.setText("Save again" if s and not m.offer_saved else "Save settings")
        self.save_btn.setVisible(not m.offer_saved)
        self.not_now_btn.setVisible(m.offer_saved)
        self.load_btn.setVisible(s is not None)
        self.forget_btn.setVisible(s is not None and not m.offer_saved)

        # curve controls
        self.undo_btn.setEnabled(m.can_undo)
        self.redo_btn.setEnabled(m.can_redo)
        self.slow_here_btn.setEnabled(has and not exporting)
        self.preset_box.setEnabled(has)
        sel = m.points[m.selected] if 0 <= m.selected < len(m.points) else None
        self.sel_speed.setEnabled(sel is not None)
        self.sel_label.setText(f"Selected point ({fmt_time(sel.t)}):" if sel else "Selected point:")
        if sel and not self.sel_speed.hasFocus():
            self.sel_speed.blockSignals(True)
            self.sel_speed.setValue(sel.speed)
            self.sel_speed.blockSignals(False)
        self.del_btn.setEnabled(sel is not None and 0 < m.selected < len(m.points) - 1)
        self.smooth_check.blockSignals(True)
        self.smooth_check.setChecked(m.smooth)
        self.smooth_check.blockSignals(False)
        self._update_time()

        # jumps
        a = m.analysis
        self.find_btn.setVisible(a in ("idle", "failed"))
        self.find_btn.setText("Try again" if a == "failed" else "Find jumps")
        self.find_btn.setEnabled(has)
        self.analysis_bar.setVisible(a == "running")
        self.cancel_analysis_btn.setVisible(a == "running")
        self.analysis_label.setVisible(a in ("ready", "failed", "running"))
        if a == "running":
            self.analysis_label.setText("Looking for the horse…")
        elif a == "failed":
            self.analysis_label.setText(f"Couldn't analyse the video: {m.analysis_message}")
        elif a == "ready":
            pct = 0 if m.frames_analysed == 0 else 100 * len(m.horse_samples) // m.frames_analysed
            self.analysis_label.setText(f"Horse found in {pct}% of the frames.")
        self.jump_options.setVisible(a == "ready")
        self.sens_buttons[m.sensitivity].setChecked(True)
        self.speed_buttons.get(m.suggested_speed, self.speed_buttons[0.5]).setChecked(True)
        self._rebuild_moments()

        # export
        self.interp_box.setCurrentIndex(self.interp_box.findData(m.interpolation))
        self.ghost_check.blockSignals(True)
        self.ghost_check.setChecked(m.reduce_ghosting)
        self.ghost_check.blockSignals(False)
        blend = m.interpolation == "BLEND"
        self.ghost_check.setVisible(blend)
        self.ghost_hint.setVisible(blend)
        self.fps_box.setCurrentIndex(max(0, self.fps_box.findData(m.output_fps)))
        self.audio_check.blockSignals(True)
        self.audio_check.setChecked(m.keep_audio)
        self.audio_check.blockSignals(False)
        curve = m.curve
        if curve and m.video:
            self.result_label.setText(f"Result: {fmt_time(curve.output_duration)} long (from "
                                      f"{fmt_time(m.video.duration)}), {m.video.width}x{m.video.height}")
        else:
            self.result_label.setText("")
        self.export_btn.setEnabled(has and not exporting)
        self.export_bar.setVisible(exporting)
        self.cancel_export_btn.setVisible(exporting)
        self.export_status.setVisible(bool(self.export_status.text()))
        self.show_btn.setVisible(not exporting and self.export_status.text().startswith("Saved to"))
        for w in (self.interp_box, self.ghost_check, self.fps_box, self.audio_check):
            w.setEnabled(not exporting)

    def _rebuild_moments(self):
        sig = (self.model.video.key if self.model.video else None, tuple(self.model.moments), tuple(sorted(self.model.disabled)))
        if getattr(self, "_moments_sig", None) == sig:
            return
        self._moments_sig = sig
        while self.moments_layout.count():
            item = self.moments_layout.takeAt(0)
            if item.widget():
                item.widget().deleteLater()
        m = self.model
        if not m.moments:
            if m.analysis == "ready":
                self.moments_layout.addWidget(hint(
                    "No jumps were found. Try a higher sensitivity, or add slow-downs yourself on the graph."))
            self.apply_btn.setVisible(False)
            return
        for i, mo in enumerate(m.moments):
            row = QWidget()
            rl = QHBoxLayout(row)
            rl.setContentsMargins(0, 0, 0, 0)
            thumb = ClickableLabel(lambda s=mo.start, e=mo.end: self.play_range(s, e))
            thumb.setPixmap(self._thumbnail((mo.start + mo.end) / 2))
            thumb.setToolTip("Play this jump")
            rl.addWidget(thumb)
            rl.addWidget(QLabel(f"<b>Jump {i + 1}</b><br>{fmt_time(mo.start)} – {fmt_time(mo.end)}"), 1)
            check = QCheckBox()
            check.setChecked(i not in m.disabled)
            check.toggled.connect(lambda _v, k=i: self.model.toggle_moment(k))
            rl.addWidget(check)
            self.moments_layout.addWidget(row)
        enabled = len(m.moments) - len(m.disabled)
        self.apply_btn.setText(f"Apply {enabled} jump{'s' if enabled != 1 else ''} to curve")
        self.apply_btn.setEnabled(enabled > 0)
        self.apply_btn.setVisible(True)

    def _thumbnail(self, t: float) -> QPixmap:
        v = self.model.video
        cap = cv2.VideoCapture(v.path)
        try:
            cap.set(cv2.CAP_PROP_POS_FRAMES, int(t * v.fps))
            ok, frame = cap.read()
        finally:
            cap.release()
        if not ok:
            return QPixmap()
        h = 64
        w = max(16, int(v.width * h / v.height))
        rgb = cv2.cvtColor(cv2.resize(frame, (w, h), interpolation=cv2.INTER_AREA), cv2.COLOR_BGR2RGB)
        return QPixmap.fromImage(QImage(rgb.data, w, h, 3 * w, QImage.Format_RGB888).copy())

    def closeEvent(self, e):
        for w in (self.analysis_worker, self.export_worker):
            if w:
                w.cancel()
                w.wait(3000)
        super().closeEvent(e)
