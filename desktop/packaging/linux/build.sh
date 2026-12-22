#!/usr/bin/env bash
# Builds the Linux desktop app: a PyInstaller folder, then a tar.gz and an AppImage from it.
# Usage: desktop/packaging/linux/build.sh <version>      (run from anywhere; output in desktop/release/)
set -euo pipefail
VERSION="${1:-dev}"
cd "$(dirname "$0")/../.."          # desktop/
ROOT="$PWD"
PKG="$ROOT/packaging/linux"
OUT="$ROOT/release"
rm -rf dist build AppDir "$OUT"
mkdir -p "$OUT"

# X11 helper libraries Qt needs that a desktop may not have installed (notably libxcb-cursor0).
EXTRA=""
for so in libxcb-cursor.so.0 libxcb-icccm.so.4 libxcb-image.so.0 libxcb-keysyms.so.1 libxcb-render-util.so.0 \
          libxcb-xinerama.so.0 libxcb-xkb.so.1 libxkbcommon-x11.so.0 libxcb-shape.so.0 libxcb-randr.so.0 \
          libva.so.2 libva-drm.so.2 libva-x11.so.2; do
  path="$(ldconfig -p | awk -v n="$so" '$1==n {print $NF; exit}')"
  if [ -n "$path" ]; then EXTRA="${EXTRA:+$EXTRA:}$path"; else echo "note: $so not found on the build machine"; fi
done
export EXTRA_LIBS="$EXTRA"

python -m PyInstaller --noconfirm --distpath dist --workpath build showjumping-slowmo.spec

echo "== self test of the packaged app =="
QT_QPA_PLATFORM=offscreen dist/showjumping-slowmo/showjumping-slowmo --selftest

# ---- tar.gz with an installer -----------------------------------------------------------------
NAME="ShowjumpingSlowMo-v${VERSION}-linux-x86_64"
STAGE="$OUT/$NAME"
mkdir -p "$STAGE"
cp -a dist/showjumping-slowmo "$STAGE/showjumping-slowmo"
cp "$PKG/install.sh" "$PKG/showjumping-slowmo.desktop" "$STAGE/"
cp showjumping_slowmo/resources/icon.png "$STAGE/showjumping-slowmo.png"
chmod +x "$STAGE/install.sh"
tar -C "$OUT" -czf "$OUT/$NAME.tar.gz" "$NAME"
rm -rf "$STAGE"

# ---- AppImage ---------------------------------------------------------------------------------
mkdir -p AppDir/usr/lib AppDir/usr/share/icons/hicolor/512x512/apps
cp -a dist/showjumping-slowmo AppDir/usr/lib/showjumping-slowmo
cp "$PKG/AppRun" AppDir/AppRun && chmod +x AppDir/AppRun
cp "$PKG/showjumping-slowmo.desktop" AppDir/
cp showjumping_slowmo/resources/icon.png AppDir/showjumping-slowmo.png
cp showjumping_slowmo/resources/icon.png AppDir/usr/share/icons/hicolor/512x512/apps/showjumping-slowmo.png
TOOL="$ROOT/appimagetool-x86_64.AppImage"
if [ ! -x "$TOOL" ]; then
  curl -fsSL -o "$TOOL" "https://github.com/AppImage/appimagetool/releases/download/continuous/appimagetool-x86_64.AppImage"
  chmod +x "$TOOL"
fi
ARCH=x86_64 "$TOOL" --appimage-extract-and-run --no-appstream AppDir "$OUT/ShowjumpingSlowMo-v${VERSION}-x86_64.AppImage"
chmod +x "$OUT"/*.AppImage
ls -lh "$OUT"
