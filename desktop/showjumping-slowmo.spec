# PyInstaller spec: builds the desktop app as a self-contained folder (dist/showjumping-slowmo/).
from PyInstaller.utils.hooks import collect_all, collect_submodules

datas, binaries, hiddenimports = [], [], []
for pkg in ("mediapipe", "imageio_ffmpeg"):
    d, b, h = collect_all(pkg)
    datas += d
    binaries += b
    hiddenimports += h
hiddenimports += collect_submodules("showjumping_slowmo")
datas += [("showjumping_slowmo/resources", "showjumping_slowmo/resources")]

# Libraries Qt's X11 plugin needs that a desktop may not have installed (added by packaging/linux/build.sh).
import os
for lib in filter(None, os.environ.get("EXTRA_LIBS", "").split(":")):
    binaries.append((lib, "."))

a = Analysis(
    ["launcher.py"],
    pathex=["."],
    binaries=binaries,
    datas=datas,
    hiddenimports=hiddenimports,
    excludes=["tkinter", "scipy", "pandas", "IPython", "pytest", "PIL.ImageQt", "matplotlib.tests", "PySide6.QtWebEngineCore", "PySide6.QtWebEngineWidgets",
              "PySide6.Qt3DCore", "PySide6.QtQuick3D", "PySide6.QtCharts", "PySide6.QtDataVisualization"],
)
pyz = PYZ(a.pure)
exe = EXE(pyz, a.scripts, [], exclude_binaries=True, name="showjumping-slowmo", console=False)
coll = COLLECT(exe, a.binaries, a.datas, strip=False, upx=False, name="showjumping-slowmo")
