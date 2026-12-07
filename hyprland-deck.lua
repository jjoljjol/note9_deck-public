-- Note9 Deck - Hyprland binds (Lua config version)
-- For machines whose Hyprland uses hyprland.lua + config/*.lua instead of hyprland.conf.
-- Append this block to ~/.config/hypr/config/binds.lua (the installer does it),
-- or require it from binds.lua. Equivalent to hyprland-deck.conf (F13-F20).
-- Verified 2026-12-05 on CachyOS / Hyprland 0.56 (Lua): hyprctl binds lists F13-F20.

---------------------------
---- NOTE9 DECK (F13-F20) ----
---------------------------
-- Note9 Deck BLE HID deck keys. Phase 1.
hl.bind("F13", hl.dsp.exec_cmd("~/note9-deck/scripts/screenshot-full.sh"))
hl.bind("F14", hl.dsp.exec_cmd("~/note9-deck/scripts/screenshot-area.sh"))
hl.bind("F15", hl.dsp.exec_cmd("~/note9-deck/scripts/mute-toggle.sh"))
hl.bind("F16", hl.dsp.exec_cmd("~/note9-deck/scripts/volume-down.sh"))
hl.bind("F17", hl.dsp.exec_cmd("~/note9-deck/scripts/volume-up.sh"))
hl.bind("F18", hl.dsp.exec_cmd("hyprlock"))
hl.bind("F19", hl.dsp.exec_cmd("systemctl suspend"))
hl.bind("F20", hl.dsp.exec_cmd("~/note9-deck/scripts/poweroff-delayed.sh"))
