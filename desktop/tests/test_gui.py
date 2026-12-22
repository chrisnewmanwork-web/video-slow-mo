import os
import subprocess
import sys

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

from PySide6.QtCore import QPoint, Qt, QUrl
from PySide6.QtTest import QTest
from PySide6.QtWidgets import QApplication

from showjumping_slowmo.core.ffmpeg import ffmpeg_exe
from showjumping_slowmo.core.jumps import Moment
from showjumping_slowmo.gui.main_window import MainWindow


@pytest.fixture(scope="module")
def app():
    return QApplication.instance() or QApplication([])


@pytest.fixture(scope="module")
def clip(tmp_path_factory):
    path = str(tmp_path_factory.mktemp("g") / "demo.mp4")
    subprocess.run([ffmpeg_exe(), "-y", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=320x240:rate=30:duration=6",
                    "-c:v", "libx264", "-pix_fmt", "yuv420p", path], check=True)
    return path


@pytest.fixture
def window(app, clip, tmp_path):
    w = MainWindow(data_dir=str(tmp_path / "projects"))
    w.settings.clear()
    w.settings.setValue("tips_seen", True)
    w.resize(1200, 800)
    w.show()
    w.open_path(clip)
    app.processEvents()
    yield w
    w.player.stop()
    w.player.setSource(QUrl())
    w.close()


def test_opens_video_and_edits_curve_with_the_mouse(window, app):
    ed, m = window.curve_editor, window.model
    assert m.video is not None and len(m.points) == 2
    p = ed._plot()
    # Click in the middle of the graph to add a point, at roughly 0.5x.
    pos = QPoint(int(ed.t_to_x(3.0)), int(ed.s_to_y(0.5)))
    QTest.mouseClick(ed, Qt.LeftButton, pos=pos)
    assert len(m.points) == 3 and abs(m.points[1].t - 3.0) < 0.1 and 0.45 < m.points[1].speed < 0.55
    # Double-click deletes it again.
    QTest.mouseDClick(ed, Qt.LeftButton, pos=pos)
    assert len(m.points) == 2
    m.undo()
    assert len(m.points) == 3


def test_wheel_zoom_and_fit(window, app):
    from PySide6.QtCore import QPointF
    from PySide6.QtGui import QWheelEvent

    ed = window.curve_editor
    before = ed.span
    centre = QPointF(ed.width() / 2, ed.height() / 2)
    ev = QWheelEvent(centre, ed.mapToGlobal(centre), QPoint(), QPoint(0, 120), Qt.NoButton, Qt.NoModifier,
                     Qt.NoScrollPhase, False)
    app.sendEvent(ed, ev)
    assert ed.span < before
    ed.fit()
    assert ed.span == pytest.approx(window.model.video.duration)


def test_slow_down_button_and_save_load(window, app):
    m = window.model
    window.seek(3.0)
    window.slow_here_btn.click()
    assert any(abs(p.t - 3.5) < 0.01 and p.speed == 0.5 for p in m.points)
    window.save_btn.click()
    assert m.saved is not None
    window.model.apply_preset("Normal")
    window.load_btn.click()
    assert any(abs(p.t - 3.5) < 0.01 for p in m.points)


def test_jump_list_shows_thumbnails_and_apply(window, app):
    m = window.model
    m.moments, m.analysis, m.frames_analysed = [Moment(1.0, 2.0, 1.0), Moment(4.0, 5.0, 1.0)], "ready", 40
    m.changed.emit()
    assert window.moments_layout.count() == 2
    assert window.apply_btn.text() == "Apply 2 jumps to curve"
    window.apply_btn.click()
    assert any(p.t == 4.0 and p.speed == 0.5 for p in m.points)


def test_export_through_the_window(window, app, tmp_path, monkeypatch):
    out = str(tmp_path / "result.mp4")
    from PySide6.QtWidgets import QFileDialog

    monkeypatch.setattr(QFileDialog, "getSaveFileName", staticmethod(lambda *a, **k: (out, "")))
    window.model.apply_preset("Slow-mo 0.25x")
    window.model.reduce_ghosting = False
    window.export()
    assert window.export_worker is not None
    import time

    deadline = time.time() + 120
    while window.export_worker is not None and time.time() < deadline:
        app.processEvents()
        time.sleep(0.02)
    assert window.export_worker is None, "export did not finish"
    assert os.path.exists(out) and os.path.getsize(out) > 10_000
    assert window.export_status.text().startswith("Saved to")


def test_sensitivity_and_speed_are_radio_buttons(window, app):
    from showjumping_slowmo.core.jumps import Sensitivity

    m = window.model
    m.analysis = "ready"
    m.changed.emit()
    assert window.sens_buttons[Sensitivity.MEDIUM].isChecked() and window.speed_buttons[0.5].isChecked()
    window.sens_buttons[Sensitivity.HIGH].click()
    window.speed_buttons[0.25].click()
    assert m.sensitivity is Sensitivity.HIGH and m.suggested_speed == 0.25
    assert window.sens_buttons[Sensitivity.HIGH].isChecked() and window.speed_buttons[0.25].isChecked()
