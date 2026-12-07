#!/usr/bin/env python3
"""Note9 Deck key listener (notebook side).

Watches the Galaxy Note9 Keyboard input device (/dev/input/event*) and runs
the deck scripts on F13-F20. This bypasses Hyprland binds: on this machine
(Hyprland 0.56 Lua, 2026-12-05) the F13-F20 binds register fine (hyprctl binds
lists them) but never execute -- not even for a trivial `touch` command, and
not even for a synthetic wtype F13. The keys DO reach the kernel input layer
(verified with a raw evdev reader), so this daemon reads them directly.

Device discovery is by name, so it survives Bluetooth reconnects that
renumber the event node. If the device disappears (Bluetooth drop) it waits
and re-discovers it.

Run as a systemd user service (note9-deck-listener.service) or from Hyprland
autostart. Needs read access to /dev/input/event* (user is in the `input`
group) and the Wayland/DBus session env for grim + notify-send.
"""
import os
import re
import struct
import subprocess
import sys
import time

DEVICE_NAME = "Galaxy Note9 Keyboard"
DECK_DIR = os.path.expanduser("~/note9-deck/scripts")
LOG = os.path.expanduser("~/note9-deck/key-listener.log")

# Linux input event codes for F13-F20.
ACTIONS = {
    183: ("screenshot-full.sh", "F13 full screenshot"),
    184: ("screenshot-area.sh", "F14 area screenshot"),
    185: ("mute-toggle.sh", "F15 mute"),
    186: ("volume-down.sh", "F16 volume-"),
    187: ("volume-up.sh", "F17 volume+"),
    188: ("__lock__", "F18 lock"),
    189: ("__suspend__", "F19 suspend"),
    190: ("poweroff-delayed.sh", "F20 poweroff"),
}

EV_KEY = 1
# struct input_event: timeval (2x long) + type u16 + code u16 + value s32
EVENT_FMT = "llHHi"
EVENT_SIZE = struct.calcsize(EVENT_FMT)


def log(msg):
    line = f"{time.strftime('%Y-%m-%d %H:%M:%S')} {msg}"
    print(line, flush=True)
    try:
        with open(LOG, "a") as f:
            f.write(line + "\n")
    except OSError:
        pass


def find_device_path():
    """Return /dev/input/eventN for the Note9 keyboard, or None."""
    name = None
    try:
        with open("/proc/bus/input/devices") as f:
            for line in f:
                if line.startswith("N: Name="):
                    name = line.split("=", 1)[1].strip().strip('"')
                elif line.startswith("H: Handlers=") and name == DEVICE_NAME:
                    m = re.search(r"event\d+", line)
                    if m:
                        return f"/dev/input/{m.group(0)}"
                    name = None
    except OSError:
        pass
    return None


def run_action(code):
    script, label = ACTIONS[code]
    env = dict(os.environ)
    env.setdefault("WAYLAND_DISPLAY", "wayland-1")
    env.setdefault("XDG_RUNTIME_DIR", "/run/user/1000")
    env.setdefault("DBUS_SESSION_BUS_ADDRESS", "unix:path=/run/user/1000/bus")
    env.setdefault("HOME", os.path.expanduser("~"))  # was a hardcoded owner home dir — redacted for public repo
    try:
        if script == "__lock__":
            # hyprlock if installed, else loginctl lock-session.
            if os.path.exists("/usr/bin/hyprlock"):
                subprocess.Popen(["hyprlock"], env=env)
            else:
                subprocess.Popen(["loginctl", "lock-session"], env=env)
            log(f"{label}: lock requested")
        elif script == "__suspend__":
            subprocess.Popen(["systemctl", "suspend"], env=env)
            log(f"{label}: suspend requested")
        else:
            path = os.path.join(DECK_DIR, script)
            subprocess.Popen(["/bin/bash", path], env=env)
            log(f"{label}: ran {script}")
    except OSError as e:
        log(f"{label}: FAILED to run: {e}")


def watch(path):
    log(f"watching {path}")
    try:
        f = open(path, "rb")
    except OSError as e:
        log(f"cannot open {path}: {e}")
        return
    with f:
        while True:
            try:
                data = f.read(EVENT_SIZE)
            except OSError as e:
                log(f"read error on {path}: {e}")
                return
            if len(data) < EVENT_SIZE:
                log(f"device {path} closed")
                return
            _, _, typ, code, value = struct.unpack(EVENT_FMT, data)
            if typ == EV_KEY and value == 1 and code in ACTIONS:
                run_action(code)


def main():
    log("note9-deck key-listener started")
    while True:
        path = find_device_path()
        if path is None:
            log("Note9 keyboard not found, retry in 5s")
            time.sleep(5)
            continue
        watch(path)
        log("device gone, re-discovering in 3s")
        time.sleep(3)


if __name__ == "__main__":
    main()
