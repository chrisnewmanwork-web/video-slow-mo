# Showjumping Slow-Mo for Linux (Mint and KDE)

The desktop version of the app. It does the same job as the Android app: open a video, shape a speed curve (or let
the app find the jumps), and export a smooth slow-motion clip with extra frames and re-timed sound.

It is a Qt 6 app (PySide6), so it looks native on **KDE Plasma** and on **Linux Mint (Cinnamon)**. Everything runs on
your computer; nothing is uploaded.

## Install

Download from the [Releases page](../../../releases) (look for "Showjumping Slow-Mo for Linux"):

- **AppImage**: make it executable (right-click > Properties > Permissions, or `chmod +x`) and double-click.
- **tar.gz**: unpack it and run `./install.sh`. This adds *Showjumping Slow-Mo* to your application menu.
  `./install.sh --uninstall` removes it.

Built for 64-bit Linux with glibc 2.35 or newer: Linux Mint 21 and 22, Kubuntu/KDE neon 22.04 and newer, and most
other current distributions. If an AppImage does not start, install FUSE 2 (`sudo apt install libfuse2`) or run it with
`--appimage-extract-and-run`.

## Use

1. **Open video** (or drop a file on the window). MP4, MOV, MKV, AVI, WebM.
2. Press **Find jumps** to have the horse detected and the jumps suggested. Click a picture to play that jump, untick
   any that are not jumps, then **Apply to curve**. 0.5x is the recommended slow-down speed.
3. Fine-tune the curve: click the graph to add a point, drag a point, double-click a point to delete it, mouse wheel
   to zoom, right-drag to pan. **Slow down here** adds a slow-down at the playhead for a jump that was missed.
   Ctrl+Z / Ctrl+Y undo and redo.
4. **Export video**: Blend with **Reduce ghosting** gives the best result, especially for video shot outdoors. The
   sound is kept and follows the speed (slower sections are lower in pitch).
5. **Save settings** keeps the curve, options and jump suggestions for that particular video. Open it again later and
   the app offers to load them.

Exporting is done on the CPU, so a 1080p clip exports at roughly 8 frames per second of output with Reduce ghosting on
(much faster with it off).

## Run from source

```bash
cd desktop
python3 -m venv .venv && . .venv/bin/activate
pip install -r requirements.txt
pip uninstall -y opencv-python opencv-contrib-python   # keep only the headless OpenCV (it clashes with Qt otherwise)
pip install --force-reinstall --no-deps opencv-contrib-python-headless
python launcher.py [video.mp4]
```

The first time you press *Find jumps*, the small detector model (about 7 MB) is downloaded once into
`~/.cache/showjumping-slowmo`. Released builds already contain it.

Tests: `pip install pytest` then `QT_QPA_PLATFORM=offscreen python -m pytest tests`.

## How it is built

`.github/workflows/release-desktop.yml` runs the tests, packages the app with PyInstaller, builds the AppImage and the
tar.gz (`desktop/packaging/linux/build.sh`) and publishes them as a GitHub Release tagged `desktop-v1.0.<run>`.
The code is in `desktop/showjumping_slowmo/`: `core/` (speed curve, jump detection, motion layers, interpolation,
audio, export, saved settings) and `gui/` (Qt interface).
