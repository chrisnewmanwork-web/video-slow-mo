import sys

from PySide6.QtGui import QIcon
from PySide6.QtWidgets import QApplication

from .gui.main_window import APP_TITLE, MainWindow


def selftest() -> int:
    """Checks that everything the app needs loads (used by the build to test the packaged app)."""
    import cv2
    import imageio_ffmpeg
    import mediapipe  # noqa: F401
    from mediapipe.tasks.python import vision  # noqa: F401

    from .core.detector import model_path  # noqa: F401
    from .core.ffmpeg import ffmpeg_exe

    app = QApplication(sys.argv)
    window = MainWindow(data_dir=None)
    window.close()
    print("ffmpeg:", ffmpeg_exe())
    print("opencv:", cv2.__version__)
    print("OK")
    return 0


def main() -> int:
    if "--selftest" in sys.argv:
        return selftest()
    app = QApplication(sys.argv)
    app.setApplicationName("showjumping-slowmo")
    app.setApplicationDisplayName(APP_TITLE)
    app.setDesktopFileName("showjumping-slowmo")
    from pathlib import Path

    icon = Path(__file__).parent / "resources" / "icon.png"
    if getattr(sys, "_MEIPASS", None):
        icon = Path(sys._MEIPASS) / "showjumping_slowmo" / "resources" / "icon.png"
    if icon.exists():
        app.setWindowIcon(QIcon(str(icon)))
    win = MainWindow()
    win.show()
    if len(sys.argv) > 1:
        win.open_path(sys.argv[1])
    return app.exec()


if __name__ == "__main__":
    sys.exit(main())
