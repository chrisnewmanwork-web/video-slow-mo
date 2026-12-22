"""The speed-curve graph: click to add points, drag to move, wheel to zoom, right-drag to pan."""
from __future__ import annotations

import math

import numpy as np
from PySide6.QtCore import QPointF, QRectF, Qt, Signal
from PySide6.QtGui import QColor, QFont, QPainter, QPainterPath, QPen
from PySide6.QtWidgets import QSizePolicy, QWidget

from ..core.curve import MAX_SPEED, MIN_SPEED
from .model import EditorModel

ACCENT = QColor("#FF8A5C")
MARGIN_L, MARGIN_R, RULER_H, MARGIN_B = 46, 14, 22, 22
GRID_SPEEDS = [0.1, 0.25, 0.5, 1, 2, 4, 8]


def fmt_time(t: float) -> str:
    m, s = divmod(max(0.0, t), 60)
    return f"{int(m)}:{s:04.1f}"


class CurveEditor(QWidget):
    seek = Signal(float)

    def __init__(self, model: EditorModel):
        super().__init__()
        self.model = model
        self.start = 0.0
        self.span = 1.0
        self.playhead = 0.0
        self._drag: str | None = None   # "point" | "pan" | "seek"
        self._pan_origin = (0.0, 0.0)
        self.setMinimumHeight(190)
        self.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Expanding)
        self.setMouseTracking(True)
        self.setFocusPolicy(Qt.StrongFocus)
        self.model.changed.connect(self._model_changed)
        self._last_video = None

    # ---- geometry ----------------------------------------------------------------------
    def _plot(self) -> QRectF:
        return QRectF(MARGIN_L, RULER_H, max(10, self.width() - MARGIN_L - MARGIN_R),
                      max(10, self.height() - RULER_H - MARGIN_B))

    @property
    def duration(self) -> float:
        return self.model.video.duration if self.model.video else 1.0

    def fit(self):
        self.start, self.span = 0.0, self.duration
        self.update()

    def _clamp_window(self):
        d = self.duration
        self.span = min(max(self.span, min(0.5, d)), d)
        self.start = min(max(self.start, 0.0), d - self.span)

    def _model_changed(self):
        if self.model.video is not self._last_video:
            self._last_video = self.model.video
            self.fit()
        self.update()

    def t_to_x(self, t: float) -> float:
        p = self._plot()
        return p.left() + (t - self.start) / self.span * p.width()

    def x_to_t(self, x: float) -> float:
        p = self._plot()
        return self.start + (x - p.left()) / p.width() * self.span

    @staticmethod
    def _log_pos(speed: float) -> float:
        return (math.log(speed) - math.log(MIN_SPEED)) / (math.log(MAX_SPEED) - math.log(MIN_SPEED))

    def s_to_y(self, speed: float) -> float:
        p = self._plot()
        return p.bottom() - self._log_pos(min(MAX_SPEED, max(MIN_SPEED, speed))) * p.height()

    def y_to_s(self, y: float) -> float:
        p = self._plot()
        f = min(1.0, max(0.0, (p.bottom() - y) / p.height()))
        return math.exp(math.log(MIN_SPEED) + f * (math.log(MAX_SPEED) - math.log(MIN_SPEED)))

    def _point_at(self, pos: QPointF) -> int:
        best, best_d = -1, 11.0
        for i, pt in enumerate(self.model.points):
            d = math.hypot(self.t_to_x(pt.t) - pos.x(), self.s_to_y(pt.speed) - pos.y())
            if d < best_d:
                best, best_d = i, d
        return best

    # ---- painting ------------------------------------------------------------------------
    def paintEvent(self, _):
        pal = self.palette()
        bg, fg = pal.window().color(), pal.windowText().color()
        faint = QColor(fg)
        faint.setAlpha(60)
        q = QPainter(self)
        q.setRenderHint(QPainter.Antialiasing)
        q.fillRect(self.rect(), bg)
        p = self._plot()
        small = QFont(self.font())
        small.setPointSizeF(max(7.0, small.pointSizeF() - 1))
        q.setFont(small)

        if self.model.video is None:
            return
        # Horizontal grid + labels
        for sp in GRID_SPEEDS:
            y = self.s_to_y(sp)
            q.setPen(QPen(faint, 1.5 if sp == 1 else 1, Qt.SolidLine if sp == 1 else Qt.DotLine))
            q.drawLine(QPointF(p.left(), y), QPointF(p.right(), y))
            q.setPen(fg)
            q.drawText(QRectF(0, y - 8, MARGIN_L - 6, 16), Qt.AlignRight | Qt.AlignVCenter, f"{sp:g}x")

        # Time ticks
        step = 10 ** math.floor(math.log10(self.span / 4)) if self.span > 0 else 1
        for mult in (1, 2, 5, 10):
            if self.span / (step * mult) <= 8:
                step *= mult
                break
        t = math.ceil(self.start / step) * step
        while t <= self.start + self.span + 1e-9:
            x = self.t_to_x(t)
            q.setPen(QPen(faint, 1))
            q.drawLine(QPointF(x, p.top()), QPointF(x, p.bottom()))
            q.setPen(fg)
            q.drawText(QRectF(x - 30, p.bottom() + 3, 60, 16), Qt.AlignHCenter, fmt_time(t))
            t += step

        q.save()
        q.setClipRect(p)
        # Suggested moments
        for i, m in enumerate(self.model.moments):
            c = QColor(ACCENT)
            c.setAlpha(25 if i in self.model.disabled else 70)
            q.fillRect(QRectF(self.t_to_x(m.start), p.top(), self.t_to_x(m.end) - self.t_to_x(m.start), p.height()), c)

        # Curve
        curve = self.model.curve
        if curve is not None:
            n = max(60, int(p.width() / 2))
            ts = np.linspace(self.start, self.start + self.span, n)
            sp = curve.speed_at_array(ts)
            path = QPainterPath(QPointF(self.t_to_x(ts[0]), self.s_to_y(sp[0])))
            for tt, ss in zip(ts[1:], sp[1:]):
                path.lineTo(self.t_to_x(tt), self.s_to_y(ss))
            q.setPen(QPen(ACCENT, 2.5))
            q.drawPath(path)

        # Playhead
        q.setPen(QPen(fg, 1.5))
        q.drawLine(QPointF(self.t_to_x(self.playhead), p.top()), QPointF(self.t_to_x(self.playhead), p.bottom()))
        q.restore()

        # Points
        for i, pt in enumerate(self.model.points):
            x, y = self.t_to_x(pt.t), self.s_to_y(pt.speed)
            if x < p.left() - 8 or x > p.right() + 8:
                continue
            sel = i == self.model.selected
            q.setPen(QPen(bg, 2))
            q.setBrush(QColor("#FFFFFF") if sel else ACCENT)
            q.drawEllipse(QPointF(x, y), 7 if sel else 5.5, 7 if sel else 5.5)
            if sel:
                q.setPen(fg)
                q.drawText(QRectF(x - 40, y - 26, 80, 16), Qt.AlignHCenter, f"{pt.speed:.2f}x")

        # Ruler (click to seek) with playhead marker
        q.setPen(Qt.NoPen)
        q.setBrush(faint)
        q.drawRect(QRectF(p.left(), 0, p.width(), RULER_H - 4))
        q.setPen(fg)
        q.drawText(QRectF(p.left() + 6, 0, p.width(), RULER_H - 4), Qt.AlignLeft | Qt.AlignVCenter,
                   "Click here to move the playhead  ·  wheel: zoom  ·  right-drag: pan")
        px = self.t_to_x(self.playhead)
        if p.left() <= px <= p.right():
            q.setBrush(fg)
            q.drawPolygon([QPointF(px - 5, 0), QPointF(px + 5, 0), QPointF(px, 8)])

    # ---- mouse ---------------------------------------------------------------------------
    def mousePressEvent(self, e):
        if self.model.video is None:
            return
        pos = e.position()
        p = self._plot()
        if e.button() in (Qt.RightButton, Qt.MiddleButton):
            self._drag, self._pan_origin = "pan", (pos.x(), self.start)
            self.setCursor(Qt.ClosedHandCursor)
            return
        if e.button() != Qt.LeftButton:
            return
        self.setFocus()
        if pos.y() < RULER_H - 2:
            self._drag = "seek"
            self.seek.emit(min(max(self.x_to_t(pos.x()), 0.0), self.duration))
            return
        if not p.adjusted(-MARGIN_L, 0, 8, MARGIN_B).contains(pos):
            return
        i = self._point_at(pos)
        if i >= 0:
            self.model.select(i)
        else:
            self.model.add_point(self.x_to_t(pos.x()), self.y_to_s(pos.y()))
        self._drag = "point"

    def mouseMoveEvent(self, e):
        pos = e.position()
        if self._drag == "point" and self.model.selected >= 0:
            self.model.move_point(self.model.selected, self.x_to_t(pos.x()), self.y_to_s(pos.y()))
        elif self._drag == "seek":
            self.seek.emit(min(max(self.x_to_t(pos.x()), 0.0), self.duration))
        elif self._drag == "pan":
            dx = pos.x() - self._pan_origin[0]
            self.start = self._pan_origin[1] - dx / self._plot().width() * self.span
            self._clamp_window()
            self.update()
        elif self.model.video is not None:
            self.setCursor(Qt.PointingHandCursor if self._point_at(pos) >= 0 else Qt.ArrowCursor)

    def mouseReleaseEvent(self, e):
        self._drag = None
        self.unsetCursor()

    def mouseDoubleClickEvent(self, e):
        i = self._point_at(e.position())
        if i >= 0:
            self.model.delete_point(i)

    def keyPressEvent(self, e):
        if e.key() in (Qt.Key_Delete, Qt.Key_Backspace) and self.model.selected >= 0:
            self.model.delete_point(self.model.selected)
        else:
            super().keyPressEvent(e)

    def wheelEvent(self, e):
        if self.model.video is None:
            return
        anchor = self.x_to_t(e.position().x())
        factor = 0.8 if e.angleDelta().y() > 0 else 1.25
        frac = (anchor - self.start) / self.span
        self.span *= factor
        self._clamp_window()
        self.start = anchor - frac * self.span
        self._clamp_window()
        self.update()
        e.accept()

    def show_time(self, t: float):
        """Bring time t into view if it is outside the zoomed window."""
        if t < self.start or t > self.start + self.span:
            self.start = t - self.span * 0.2
            self._clamp_window()
            self.update()
