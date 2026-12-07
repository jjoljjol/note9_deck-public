#!/bin/bash
# Note9 Deck — PC-side installer (Phase 1)
# Run ON the laptop: ./install-notebook.sh
# Copies deck files to ~/note9-deck, makes scripts executable,
# checks dependencies, and adds the source line to hyprland.conf.
set -euo pipefail

SRC_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEST="$HOME/note9-deck"
HYPR_CONF="$HOME/.config/hypr/hyprland.conf"
SOURCE_LINE="source = ~/note9-deck/hyprland-deck.conf"

echo "== Note9 Deck installer (Phase 1) =="
echo "Source: $SRC_DIR"
echo "Target: $DEST"

mkdir -p "$DEST"
cp "$SRC_DIR/deck.yaml" "$DEST/"
cp "$SRC_DIR/hyprland-deck.conf" "$DEST/"
cp "$SRC_DIR/hyprland-deck.lua" "$DEST/" 2>/dev/null || true
mkdir -p "$DEST/scripts"
cp "$SRC_DIR/scripts/"*.sh "$DEST/scripts/"
chmod +x "$DEST/scripts/"*.sh
echo "Copied files, scripts are executable:"
ls -l "$DEST/scripts/"

echo ""
echo "== Dependency check =="
MISSING=0
for cmd in grim slurp wpctl hyprlock notify-send systemctl; do
  if command -v "$cmd" >/dev/null 2>&1; then
    echo "  OK   $cmd"
  else
    echo "  MISSING  $cmd"
    MISSING=1
  fi
done
if [ "$MISSING" -eq 1 ]; then
  echo "Install the missing tools first (e.g. grim, slurp, pipewire, hyprlock, libnotify)."
fi

echo ""
echo "== Hyprland binds =="
BINDS_LUA="$HOME/.config/hypr/config/binds.lua"
if [ -f "$HYPR_CONF" ]; then
  if grep -qxF "$SOURCE_LINE" "$HYPR_CONF"; then
    echo "Already present in $HYPR_CONF"
  else
    echo "$SOURCE_LINE" >> "$HYPR_CONF"
    echo "Added: $SOURCE_LINE"
  fi
elif [ -f "$BINDS_LUA" ]; then
  # Lua-based Hyprland config (hyprland.lua + config/*.lua, no hyprland.conf):
  # append the Lua binds block instead of a source line.
  if grep -q "NOTE9 DECK" "$BINDS_LUA"; then
    echo "Deck binds already present in $BINDS_LUA"
  else
    cp "$BINDS_LUA" "$BINDS_LUA.bak-note9deck-$(date +%Y%m%d)"
    cat "$SRC_DIR/hyprland-deck.lua" >> "$BINDS_LUA"
    echo "Appended Lua deck binds to $BINDS_LUA"
  fi
else
  echo "WARNING: neither $HYPR_CONF nor $BINDS_LUA found."
  echo "Add the binds manually from hyprland-deck.conf or hyprland-deck.lua."
fi

echo ""
echo "== Next steps =="
echo "1. Reload Hyprland:  hyprctl reload   (or log out and back in)"
echo "2. Test a script:    ~/note9-deck/scripts/screenshot-full.sh"
echo "   Then check:       ls ~/Pictures/Note9Deck/"
echo "3. Pair the Note9 (Bluetooth, device name 'Note9 Deck') and tap a deck button."
echo "Done."
