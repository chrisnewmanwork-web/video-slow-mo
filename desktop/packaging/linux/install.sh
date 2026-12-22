#!/usr/bin/env bash
# Installs Showjumping Slow-Mo for the current user (no root needed): ./install.sh
# Remove it again with: ./install.sh --uninstall
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
OPT="$HOME/.local/opt/showjumping-slowmo"
BIN="$HOME/.local/bin"
APPS="$HOME/.local/share/applications"
ICONS="$HOME/.local/share/icons/hicolor/512x512/apps"

if [ "${1:-}" = "--uninstall" ]; then
  rm -rf "$OPT" "$BIN/showjumping-slowmo" "$APPS/showjumping-slowmo.desktop" "$ICONS/showjumping-slowmo.png"
  echo "Showjumping Slow-Mo was removed."
  exit 0
fi

mkdir -p "$OPT" "$BIN" "$APPS" "$ICONS"
rm -rf "$OPT"
mkdir -p "$OPT"
cp -a "$HERE/showjumping-slowmo/." "$OPT/"
ln -sf "$OPT/showjumping-slowmo" "$BIN/showjumping-slowmo"
cp "$HERE/showjumping-slowmo.png" "$ICONS/showjumping-slowmo.png"
sed "s|^Exec=.*|Exec=$OPT/showjumping-slowmo %f|" "$HERE/showjumping-slowmo.desktop" > "$APPS/showjumping-slowmo.desktop"
command -v update-desktop-database >/dev/null && update-desktop-database "$APPS" || true
command -v gtk-update-icon-cache >/dev/null && gtk-update-icon-cache -q -t "$HOME/.local/share/icons/hicolor" || true
echo "Installed. Find 'Showjumping Slow-Mo' in your application menu, or run: showjumping-slowmo"
