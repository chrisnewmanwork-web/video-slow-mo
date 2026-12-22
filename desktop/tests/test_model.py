import os
import sys

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

from showjumping_slowmo.core.jumps import HorseSample, Moment, Sensitivity
from showjumping_slowmo.core.projects import ProjectStore, SavedProject
from showjumping_slowmo.core.video import VideoInfo
from showjumping_slowmo.core.curve import SpeedPoint
from showjumping_slowmo.gui.model import EditorModel


def make_video(name="clip.mp4", d=10.0):
    return VideoInfo(path="/x/" + name, name=name, width=1920, height=1080, fps=30.0,
                     frame_count=int(d * 30), duration=d, size_bytes=1234)


@pytest.fixture
def model(tmp_path):
    m = EditorModel(ProjectStore(tmp_path / "projects"))
    m.load_video(make_video())
    return m


def test_add_move_delete_and_undo(model):
    model.add_point(4.0, 0.5)
    assert [round(p.t, 2) for p in model.points] == [0.0, 4.0, 10.0]
    model.move_point(1, 5.0, 0.4)
    model.move_point(1, 5.5, 0.3)   # same drag: one undo step
    assert model.points[1].t == 5.5
    model.undo()
    assert model.points[1].t == 4.0 and model.points[1].speed == 0.5
    model.redo()
    assert model.points[1].t == 5.5
    model.delete_point(1)
    assert len(model.points) == 2
    model.undo()
    assert len(model.points) == 3


def test_end_points_keep_their_time_and_speed_snaps(model):
    model.move_point(0, 3.0, 1.02)
    assert model.points[0].t == 0.0 and model.points[0].speed == 1.0
    model.move_point(1, 3.0, 99)
    assert model.points[1].t == 10.0 and model.points[1].speed == 8.0


def test_slow_down_at_playhead(model):
    model.suggested_speed = 0.5
    model.slow_down_at(5.0)
    speeds = {round(p.t, 2): p.speed for p in model.points}
    assert speeds[4.5] == 0.5 and speeds[5.5] == 0.5
    assert model.points[0].t == 0.0 and model.points[-1].t == 10.0
    assert [p.t for p in model.points] == sorted(p.t for p in model.points)
    model.undo()
    assert len(model.points) == 2


def test_suggestions_apply(model):
    model.moments = [Moment(2, 3, 1), Moment(6, 7, 1)]
    model.disabled = {0}
    model.apply_suggestions()
    assert any(p.t == 6.0 and p.speed == 0.5 for p in model.points)
    assert not any(p.t == 2.0 for p in model.points)


def test_save_and_reload_per_video(model, tmp_path):
    model.add_point(4.0, 0.5)
    model.moments = [Moment(3, 5, 1)]
    model.analysis, model.frames_analysed = "ready", 80
    model.horse_samples = [HorseSample(0.125, 0.5, 0.25)]
    model.reduce_ghosting, model.output_fps = False, 30
    model.save_project()

    other = EditorModel(ProjectStore(tmp_path / "projects"))
    other.load_video(make_video())          # same video again
    assert other.offer_saved and other.saved is not None
    other.load_saved()
    assert [p.t for p in other.points] == [0.0, 4.0, 10.0]
    assert other.reduce_ghosting is False and other.output_fps == 30
    assert other.analysis == "ready" and other.moments == [Moment(3, 5, 1)]
    other.undo()
    assert len(other.points) == 2

    different = EditorModel(ProjectStore(tmp_path / "projects"))
    different.load_video(make_video("other.mp4"))
    assert not different.offer_saved


def test_mismatched_saved_project_is_dropped(model):
    model.add_point(4.0, 0.5)
    model.save_project()
    model.saved.points[-1] = SpeedPoint(99.0, 1.0)
    model.offer_saved = True
    model.load_saved()
    assert model.saved is None


def test_project_json_round_trip():
    p = SavedProject(1.5, [SpeedPoint(0, 1), SpeedPoint(2, 0.5)], True, "BLEND", True, 0, 0.5, "MEDIUM",
                     [Moment(1, 2, 3)], [0], [HorseSample(0.1, 0.2, 0.3)], 10)
    assert SavedProject.from_json(p.to_json()) == p
    assert SavedProject.from_json("garbage") is None


def test_sensitivity_recomputes_moments(model):
    model.analysis = "ready"
    model.set_sensitivity(Sensitivity.LOW)
    assert model.sensitivity is Sensitivity.LOW
